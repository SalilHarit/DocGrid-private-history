# Source-level architecture audit — DocGrid backend at 247ee6d7

**Date:** 19 December 2026. **Scope:** `apps/backend`, V1/V2 migrations, development security and configuration, Docker PostgreSQL and available integration tests. **Method:** read source on GitHub at the exact main SHA; distinguish static source guarantees from executed experiments. **Status:** audit findings, not approved design changes. Companion: [experiment notebook](engineering-experiments-2026-12-19.md), [progress record](engineering-progress-verification-2026-12-19.md).

## 1. Dependency and component inventory

| Layer | Actual source / dependency | Behavior and boundary |
|---|---|---|
| JVM / build | [`build.gradle`](../apps/backend/build.gradle), [Gradle wrapper](../apps/backend/gradle/wrapper/gradle-wrapper.properties) | Java toolchain 21, Spring Boot plugin 4.2.0, Spring dependency management 1.1.7, PDFBox 3.0.8; pinned wrapper; no separately deployed worker. |
| MVC | [`DocumentUploadController`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/document/api/DocumentUploadController.java), [`DocumentReadController`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/document/api/DocumentReadController.java) | Multipart POST, CSRF GET, list/detail/download. Authentication principal propagated into service. Controllers active only under `dev` profile. |
| Spring Security | [`DevSecurityConfiguration`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/configuration/DevSecurityConfiguration.java) | In-memory users, PBKDF2 password hashes, HTTP Basic, CSRF enabled, health public, remaining routes authenticated. Development-only, not OIDC/tenant security. |
| Identity | [`LocalDocumentOwner`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/identity/LocalDocumentOwner.java) | Deterministic UUID derived from local username; **all dev users share one fixed workspace**. Workspace-isolation tests may use direct SQL fixture creation, not independently authenticated tenants. |
| Upload application | [`DocumentUploadService`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/document/application/DocumentUploadService.java) | Hash/stage, PDFBox validate, promote, then DB metadata transaction. Transaction-scoped PostgreSQL advisory lock for workspace+digest duplicate classification. |
| Read application | [`DocumentReadService`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/document/application/DocumentReadService.java) | Ownership predicates, repeatable-read list/count snapshot, current version via lateral query, original streaming. |
| Storage | [`LocalUploadStorage`](../apps/backend/src/main/java/com/codeforgelabs/docgrid/storage/LocalUploadStorage.java) | Local private paths, 64 KiB streaming buffer, random temp file, atomic rename request, best-effort delete, size/path validation. |
| Persistence | [V2 migration](../apps/backend/src/main/resources/db/migration/V2__document_upload_metadata.sql) | `stored_object`, `document`, `document_version`; unique storage keys and version/object relationships, digest length/positive size; no upload-intent state or filesystem lease. |
| JDBC / pool | [`application-dev.yaml`](../apps/backend/src/main/resources/application-dev.yaml) | `JdbcTemplate` uses datasource/Hikari; 5 max connections, 5 s acquisition timeout; Flyway separate migrator credentials. |
| JPA / Hibernate | [`application.yaml`](../apps/backend/src/main/resources/application.yaml) | JPA starter present, `ddl-auto: validate`, `open-in-view: false`; upload/read business queries use **JdbcTemplate, not JPA repositories**. Do not attribute their SQL behavior to Hibernate dirty checking or flush semantics. |
| Infrastructure | [Compose](../infrastructure/docker/compose.yml) | Pinned PostgreSQL 17.12 image/digest, loopback port, named volume, 1 CPU, 512 MiB, 128 PIDs, health check, separate `db-init`. |
| Verification | [upload tests](../apps/backend/src/test/java/com/codeforgelabs/docgrid/DocumentUploadTests.java), [storage test](../apps/backend/src/test/java/com/codeforgelabs/docgrid/LocalUploadStorageTests.java), [migration tests](../apps/backend/src/test/java/com/codeforgelabs/docgrid/PostgreSqlMigrationTests.java), [duplicate-race test](../apps/backend/src/test/java/com/codeforgelabs/docgrid/DocumentDuplicateRaceTests.java) | Source contains functional and negative tests; existence does not prove they passed on this SHA. |

## 2. End-to-end request and transaction sequence

```mermaid
sequenceDiagram
    participant C as Authenticated client
    participant M as Spring MVC + Security
    participant U as DocumentUploadService
    participant F as LocalUploadStorage / OS
    participant P as PDFBox
    participant D as JDBC / Hikari / PostgreSQL
    C->>M: POST /api/v1/documents (multipart, CSRF)
    M->>U: upload(InputStream, maxBytes, filename, username)
    U->>F: stage to .upload-*.part; SHA-256, count
    U->>P: validate PDF header and parse
    U->>F: promote to UUID/original.pdf (ATOMIC_MOVE)
    Note over F,D: FILE EXISTS, DB ROW MAY NOT
    U->>D: BEGIN REQUIRES_NEW READ_COMMITTED
    U->>D: pg_advisory_xact_lock(workspace+digest)
    U->>D: SELECT EXISTS committed workspace match
    U->>D: INSERT stored_object, document, document_version
    U->>D: COMMIT
    D-->>U: success or error / ambiguous acknowledgement
    U-->>M: DocumentMetadata
    M-->>C: HTTP 201 after successful commit
```

### Exact code references (1-based, main SHA)

- `DocumentUploadService.java:40–57`: `TransactionTemplate` created with `REQUIRES_NEW`, `READ_COMMITTED`, 5-second timeout; a semaphore of 2 PDF validation slots.
- `DocumentUploadService.java:59–80`: transaction-local `lock_timeout=3000ms`, `pg_advisory_xact_lock(hashtextextended(workspace:digest,0))`. The 64-bit hash is a lock key, **not** a unique constraint; collisions would cause unnecessary serialization, not duplicate-document equality.
- `DocumentUploadService.java:82–94`: stage, validate, generate UUID, **promote**, then `writeMetadata`.
- `DocumentUploadService.java:96–126`: header check, PDFBox `RandomAccessReadBufferedFile` and `PDFParser`, encrypted/zero-page rejection; parser runs synchronously in request JVM.
- `DocumentUploadService.java:128–183`: duplicate query and three inserts inside transaction; known rollback/cannot-begin branch calls `discardOriginal`, ambiguous commit branch preserves bytes.
- `LocalUploadStorage.java:35–59`: unique `.part`, 64 KiB buffer, bounded byte count, digest; normal exceptions attempt deletion.
- `LocalUploadStorage.java:61–74`: create UUID directory and request `Files.move(..., ATOMIC_MOVE)`; does not call `FileChannel.force` or directory fsync.
- `LocalUploadStorage.java:76–108`: original path/key/size checks, resource stream and best-effort discard.
- `LocalUploadStorage.java:148–155`: deletion failure logged and swallowed.
- `DocumentReadService.java:28–39`: `CROSS JOIN LATERAL` highest-version selection and workspace+owner predicates.
- `DocumentReadService.java:51–70`: list/count inside read-only `REPEATABLE_READ` transaction; avoids count/list snapshot disagreement caused by intervening commits in that transaction.
- `DocumentReadService.java:79–109`: download resolves authorized metadata before file access, missing/unavailable original becomes 503; no read-time SHA-256 check.
- `application-dev.yaml`: 50 MB multipart file cap, 51 MB request cap, `file-size-threshold: 0B`, pool max 5, 5 s wait.
- `V2__document_upload_metadata.sql:1–35`: schema constraints, indexes, and `SELECT, INSERT` runtime grants.

Line numbers are source-navigation aids for the cited main revision; recheck after code changes.

## 3. Actual guarantees versus unsupported assumptions

| Area | Guaranteed by source / SQL under stated conditions | Not guaranteed / failure mode |
|---|---|---|
| Multipart input | One `file` part enforced in controller; Spring servlet multipart caps configured. | Resource use before controller may include servlet temp disk; parser CPU/memory are not isolated. |
| Hash/stream | SHA-256 and size calculated during staging; fixed application buffer. | O(1) application copy buffer does not imply O(1) total parser/JVM/servlet memory. |
| PDF validity | Header + PDFBox parse and page/encryption checks. | Not antivirus, CDR, OCR, sandboxing, or a hard wall-clock timeout for untrusted parsing. Semaphore `tryAcquire` rejects at >2 concurrent validators; it does not queue. |
| File names | User filename used for sanitized title, not final path; UUID object key. | Root directory permissions vary by platform; Windows POSIX mode arguments are ignored; NTFS ACL must be configured separately. |
| File promotion | Atomic rename **requested**; same filesystem atomicity where supported. | No DB atomicity, crash durability, automatic orphan cleanup, cross-filesystem fallback, or protection against externally writable paths. |
| DB metadata | Three inserts share a transaction; FKs and unique keys constrain references. | File operation cannot roll back; metadata commit acknowledgement can be ambiguous; no durable intent row to enumerate attempts. |
| Duplicate flag | Transaction-scoped advisory lock serializes *cooperating* writers with same workspace+digest key; query checks committed rows. | No unique digest constraint; external/non-cooperating writers can bypass lock; 3 s timeout can reject contention; observed test failure requires reproducible diagnosis. |
| Authorization | Query filters on workspace+owner and inaccessible IDs return 404. | All dev users share workspace; no production tenant model or audit trail. |
| Download | Authorized row selected; path/key and expected size checked, symlinks avoided for file open. | A file can change between attribute check and stream open; no hash verification or immutable OS file permissions guaranteed; a missing file returns 503, not repair. |
| Pagination | Stable `created_at DESC, id DESC` ordering and repeatable-read count/list snapshot. | Offset pagination degrades at large offsets and page boundaries can shift between separate requests; no keyset cursor. |
| Connection contention | Pool max 5, 5 s acquisition wait, transaction timeout 5 s; lock timeout 3 s. | Pool exhaustion, lock queues, timeouts, throughput and tail latency not measured; transactions can be delayed by I/O or locks. |
| Flyway/JPA | Migrator credentials separate; Hibernate schema validation rather than auto-DDL. | Hibernate does not manage JdbcTemplate transactions; Flyway does not reconcile binary files. |
| Readiness | DB included in dev readiness; liveness independent. | `UP` does not imply storage integrity, no orphans, or successful recovery. |
| Restart | DB persisted in named volume and files persist under configured root. | No observed startup cleanup for stranded `.part` or promoted orphan. |

## 4. Transaction, isolation and concurrency reasoning

**Database duplicate classification.** Within `writeMetadata`, Spring binds the JDBC connection to the transaction; the advisory transaction lock persists until commit/rollback. For cooperating uploads with the *same* workspace and SHA-256, a second transaction should wait and then evaluate `SELECT EXISTS` after the first commits at `READ_COMMITTED`. This is a **source-based prediction** that must be reconciled with the local failed concurrent assertion; do not assert all tests pass. A 3 s lock timeout can turn contention into a 503, so both-201 behavior is not assured under arbitrary scheduling.

**Filesystem gap.** The move occurs before transaction start. Crash after promotion/before commit leaves bytes with no DB reference; crash during staging leaves `.part`. An eventual scan that relies only on absence of committed DB rows will misclassify a valid in-flight upload. The T02/T03/T04/T05 experiments in the companion notebook directly exercise these boundaries.

**Commit ambiguity.** A JDBC exception while COMMIT acknowledgement is in flight does not prove rollback. The implementation intentionally retains the file for uncertain outcomes. Any future reconciler must query authoritative DB state before deletion and still handle concurrent active attempts.

**Database fencing.** A `WHERE state='PROMOTED' AND fencing_token=...` conditional update is a useful compare-and-set. PostgreSQL row locking and `READ_COMMITTED` rechecks allow one winner. But a database fencing token is not passed to `Files.write` or checked by the OS. Filesystem paths must have an independent safe ownership/immutability strategy.

## 5. Resource contention and operational impact

- **Servlet thread:** blocked during streaming, synchronous PDF parsing, file move, lock wait and metadata transaction. A slow client or large parser workload ties up request capacity.
- **PDFBox:** at most two concurrent validators in this singleton service, but parser allocations and CPU are not fully bounded by the semaphore; PDFBox temp cache is configured, not a process sandbox. A JVM-wide OOM or fatal crash can affect unrelated API requests.
- **Hikari:** 5 maximum pooled connections in dev. A 5 s connection acquisition timeout is distinct from PostgreSQL `lock_timeout` (3 s) and Spring transaction timeout (5 s). Investigate how each exception maps to 503 and how many concurrent requests exhaust the pool.
- **PostgreSQL:** unique constraints enforce storage keys and version object mapping, but no unique digest means duplicate classification is advisory. Advisory locks have no independent row in `pg_locks` identifying an upload intent; holding transaction also consumes a connection.
- **Filesystem:** disk capacity, temp file accumulation, antivirus/Windows file sharing, NTFS ACL, atomic move support, open handle semantics and cleanup permissions are operational variables. `Files.deleteIfExists` failure is swallowed, making reconciliation observability important.
- **Metrics:** Actuator health/metrics exposed under dev profile with auth on metrics. These are live observations, not durable audit events or performance evidence.

## 6. Threats, severity and test design

| Finding | Classification | Reproduction / next verification |
|---|---|---|
| Persistent promoted orphan after crash | **Verified in isolated app experiment (T02)** | Kill JVM after promotion while DB metadata blocked; confirm file, 0/0/0 rows, restart, recheck. |
| In-flight file appears unreferenced | **Verified (T03)** | Hold advisory lock, inspect file and DB before releasing; then confirm HTTP 201 and committed row. |
| Stranded staging file | **Verified (T04/T05)** | Kill mid-stage; hash/size before and after restart. |
| Unsafe naïve cleanup predicate | **Design flaw supported by T03; no deletion executed** | Run scanner in dry-run against paused upload, assert it must not classify active upload as reclaimable. |
| Stale DB writer blocked by fencing token | **Verified in disposable SQL simulation (C3)** | Two sessions, `pg_sleep`, `pg_blocking_pids`, conditional updates, inspect final state. |
| Stale OS writer could alter file despite DB token | **Isolated filesystem simulation (C4)** | Disposable temp path; compare hash/size. Integrated application defect not proven. |
| Concurrent duplicate assertion failed locally | **Observed test failure, not fully root-caused** | Fix environment, pin exact source/test, rerun; capture both HTTP statuses, saved flags, advisory lock wait, DB rows. |
| Missing source-level recovery state machine | **Verified by V2 and upload/storage source inspection** | Proposed migration/ADR, then crash matrix and safe cleanup tests. |
| Power-loss durability | **Unverified hypothesis** | Explicit fsync and crash/recovery tests on named filesystem; JVM kill is not power loss. |
| Production security / multi-tenant isolation | **Not established** | Threat model, authz matrix, TLS, credential lifecycle, ACL and audit tests. |

## 7. Architecture options and milestone impact

1. **Manual reconciliation (minimum M02 mitigation):** Document operator inspection, keep automatic deletion disabled, alert on abandoned files. Lower complexity; unbounded disk growth and human error remain.
2. **Durable intent/recovery protocol (preferred candidate, not approved):** Durable attempt ID and state, unique per-attempt immutable object paths, conditional publish/fencing, liveness/lease semantics, quarantine, idempotent retries, filesystem ownership checks and audit events. Needs failure-state design and ADR; DB CAS alone is insufficient.
3. **Object storage later (M06):** Changes object durability and API but still lacks atomic DB+object-store transaction. Does not remove reconciliation requirement.

**Gate recommendation:** Treat verified crash gaps as an explicit M02 risk decision before claiming T03 complete. Keep future DG-011 (M04 job claims/leases) distinct from local DG-011-Txx experimental names.

## 8. Reproducibility and review limits

This document was written by reading the GitHub source at `247ee6d7`; it is **not** a new exhaustive dynamic test run. The local experiment branch, changed test file and evidence archives were not fetched from the owner's Windows machine. Do not equate source citations with independent replay. Use the companion notebook for known outputs, exact environment identifiers, SQL and reproduction plans.

**Review questions:** (a) Is manual reconciliation an acceptable interim M02 operating constraint? (b) Which durable ownership evidence permits safe cleanup of an object whose uploader may still be active? (c) Which concurrency semantics must FR-004 guarantee under lock timeout?
