# Engineering progress and verification record — 30 Nov–19 Dec 2026

> **Detailed engineering record:** This page is an executive index, **not the complete audit**. Read the [source-level architecture audit](engineering-source-audit-2026-12-19.md) for Java/Spring MVC/Security, JDBC/HikariCP, PostgreSQL, PDFBox, filesystem internals, code references and failure modes; read the [experiment notebook](engineering-experiments-2026-12-19.md) for DG-009 and DG-011 setup, controls, SQL, race-order observations, hashes, reproducibility and limitations. The companion documents contain the technical evidence omitted from the original version of this page.

**Status:** Evidence-based retrospective; documentation only. **Baseline:** `main` at `247ee6d7f6f2ce40df89c367ee6a78b792b661bf` when prepared (19 Dec 2026). **Scope:** M01 foundation, M02 upload/access, concurrency investigation, DG-011-* experimental storage-consistency investigation, and outstanding gates. This document does **not** approve new architecture or change requirements.

> **Naming caution:** The experimental prefix **DG-011-Txx** below was used in local investigation of *storage consistency*. The normative backlog's **DG-011** is a **future M04 claims/leases/cancellation ticket** (FR-008/FR-009). These are **not the same completed ticket**. Similarly, experimental `T02` etc. are not necessarily the SRS's canonical verification `T02`. Preserve this distinction when updating planning or traceability.

## 1. Executive findings

1. **M01 foundation is approved and evidenced.** The repository records owner approval on 17 Dec, and a clean local verification on 4 Dec (four scaffold tests and one PostgreSQL migration test, zero failures/skips) against commit `abbd0c102595705be58c374c928932ffa59d35f1`. These are **recorded historical results**, not tests rerun for this documentation commit.
2. **M02 upload/access implementation exists on main.** The repository contains authenticated PDF upload, immutable-key local storage, checksum/metadata persistence, owner-scoped listing/detail/download and a saved advisory workspace duplicate flag. Existing traceability labels FR-001–004 verified; **additional failure-mode investigations qualify those claims**.
3. **The file and database are not one atomic resource.** A forced JVM termination after file promotion and before metadata commit left a persistent unreferenced original; forced termination during staging left a `.part` file. Successful uploads can also have a *temporary* unreferenced promoted file.
4. **Database-side coordination was experimentally validated in both race orders**, using a disposable `public.dg011_t06_intent` table in an isolated PostgreSQL 17.12 container: the losing conditional update blocked on the winning transaction, then affected zero rows.
5. **Database fencing does not fence the filesystem.** A deliberately unfenced stale-writer simulation overwrote a disposable Windows temp file. This proves OS write capability, **not** that DocGrid currently executes that sequence.
6. **Recovery is not complete.** No integrated durable upload-intent/reconciliation protocol, automatic safe cleanup, or end-to-end filesystem fencing was verified. Do not claim crash-safe upload storage, complete DG-011, or production readiness.

## 2. Project evolution and milestone chronology

| Date / stage | Work and evidence | Status / limitation |
|---|---|---|
| 30 Nov 2026 | v0.1 charter, SRS, architecture, detailed design, security, verification, roadmap, ADR-0001 and repository workflow established. Chose incremental architecture: one JVM + PostgreSQL + local files, then durable jobs, workers, messaging only after measured justification. | Accepted design baseline; later stages remain proposals. |
| M01 DG-001–006 | Repository/docs, JDK 21 / Gradle wrapper / Spring Boot scaffold, PostgreSQL 17.12 Compose and Flyway, separate migrator/runtime roles, Testcontainers verification, owner walkthrough. | Backlog marks Done; owner walkthrough records M01 approved 17 Dec. |
| 1–2 Dec | Hosted DG-005 Actions runs reportedly failed to start with no jobs run. | Hosted CI success **not** established; local verification was adopted. |
| 4 Dec | Recorded Windows Temurin 21.0.10+7, Gradle 9.9.3, Docker Engine 29.1.3; clean local verifier passed 5 tests, dev smoke, V1 Flyway; readiness/liveness and authenticated metrics regression documented. | Recorded in `docs/m01-owner-walkthrough.md`; do not conflate with current HEAD execution. |
| M02 DG-007 | PDF streaming/staging, SHA-256, validation, promotion, metadata and cleanup; V2 tables and constraints. | Backlog Done; recovery limitations below. |
| M02 DG-008 | Owner-scoped list/detail/download and workspace-scoped duplicate classification. | Backlog In review; traceability records FR-003/004 tests as verified. Do not infer owner sign-off. |
| 17–19 Dec | Source-level architecture audit and targeted concurrency/crash experiments. | Findings in sections 3–7; local evidence is not automatically committed to GitHub. |
| M03 onward | PDF extraction, durable jobs, workers, Kafka, search, OIDC, observability, Kubernetes, benchmarks. | Milestone gates not met merely by branch names or prototypes. |

Relevant existing references: [SRS](02-SRS.md), [architecture](03-architecture.md), [detailed design](04-detailed-design.md), [verification](06-verification.md), [roadmap](08-roadmap.md), [M01 walkthrough](m01-owner-walkthrough.md), [backlog](../planning/backlog.csv), [traceability](../planning/traceability.csv), [ADR-0001](adr/0001-baseline.md), [DG-007 review](dg007-upload-review.md), [DG-008 review](dg008-document-access-review.md).

## 3. Source-level implementation model (reviewed baseline)

### Runtime and persistence boundaries

- **HTTP/auth:** Spring MVC/Security handles authenticated upload and owner-scoped read paths. The dev profile uses local Basic/session-CSRF behavior; this is not production identity.
- **Upload staging:** `LocalUploadStorage.stage` streams to a unique `.upload-*.part` file while counting and hashing bytes. On ordinary caught exceptions, cleanup is attempted.
- **Promotion:** `LocalUploadStorage.promote` moves staged bytes into a UUID-derived `original.pdf` path, requesting an atomic filesystem move. A same-filesystem atomic rename is not a transaction with PostgreSQL, nor a guarantee of crash durability after power loss.
- **Metadata:** `DocumentUploadService.upload` promotes the file **before** writing `stored_object`, `document`, and `document_version` inside a `TransactionTemplate` with `REQUIRES_NEW`, `READ_COMMITTED`, a bounded timeout and advisory-lock handling for duplicate classification. A known metadata failure triggers best-effort deletion; an ambiguous commit outcome deliberately preserves the file rather than risk deleting committed content.
- **Schema:** Flyway V2 declares `docgrid.stored_object` with UUID primary key, unique storage key, 32-byte SHA-256, positive byte size, document/version relationships, indexes, and scoped runtime grants. It does **not** provide a durable upload intent or a recoverable filesystem ownership state machine.
- **Resource model:** Single JVM shares servlet threads, JDBC/Hikari connections, PDF validation CPU/heap and local disk. In the dev profile the configured Hikari maximum pool size is 5 and connection timeout is 5 seconds. No independent service-level throughput or resource-saturation measurements were completed in this investigation.

**Core invariant gap:** PostgreSQL commit/rollback cannot atomically include a normal filesystem move, write or delete. A crash can strand an artifact between these boundaries. Ordinary cleanup exception handling is not crash recovery.

### Duplicate classification investigation (DG-009 experimental verification)

- A local test `DocumentUploadTests.concurrentIdenticalUploadsPreserveDuplicateClassification` was reported failing: expected exactly one of two simultaneous first-time uploads to be marked duplicate; observed zero.
- The competing reproduction `DocumentDuplicateRaceTests.concurrentFirstUploadsCanBothPersistAsNonDuplicates` initially **did not execute its test body**: Spring context failed because `DOCGRID_DEV_PASSWORD` was unresolved.
- Therefore distinguish the observed **test assertion failure** from the stronger unverified claim that both first uploads can commit as nonduplicates in every supported configuration. The duplicate flag's documented contract is advisory and workspace-scoped; exact concurrency semantics require explicit acceptance criteria and a reproducible integration test.
- A separate branch `fix/DG-010-m02-duplicate-classification` exists remotely; branch existence does not prove its changes are merged or tested.

## 4. Storage consistency experiments — observed evidence

**Environment:** Windows PowerShell 5.1, Java 21, PostgreSQL 17.12; isolated Docker container `docgrid-dg011-postgres-1` (container ID `52fbffe55904b209c71f9095ab8fa7d1b0847b8e7322a5209c55a1a3531c0c77`), DB `docgrid`, isolated host port 15433. Local verification worktree `DocGrid-DG009-verification` on `test/DG-011-storage-consistency`; reported baseline HEAD `247ee6d7f6f2ce40df89c367ee6a78b792b661bf`. Do not assume this local branch or modified tests are published.

| Experiment | Procedure | Observed | Interpretation |
|---|---|---|---|
| DG-011-T02 | Terminate JVM after filesystem promotion but before DB metadata commit; restart | Original file persisted; `stored_object`, `document`, `document_version` matching rows = 0; readiness returned UP after restart | **Verified persistent orphan** in the tested crash window. |
| DG-011-T03 | Block metadata transaction while promoted file exists, then release and complete HTTP upload | Promoted file visible with zero committed matching rows; upload subsequently returned HTTP 201 and metadata became committed. A targeted Gradle test was reported `BUILD SUCCESSFUL`. | **Verified transient unreferenced file during legitimate in-flight upload**. A scanner must not delete solely on “file exists, no committed DB reference.” |
| DG-011-T04-A | Force-kill JVM during staging | 4,096-byte `.upload-*.part` remained | **Verified staging artifact** after abnormal termination. |
| DG-011-T05-A | Restart app with stranded staging file | File survived restart; matching metadata counts remained zero | **No automatic cleanup observed** in this run; does not rule out every possible manual/periodic path. |
| DG-011-T06-A | Evaluate naive orphan predicate against T03 | In-flight promoted file meets predicate | **Unsafe classification hypothesis supported by T03**; no destructive scanner was executed. |
| DG-011-T06-C3 | Concurrent SQL state-transition race, both orders, disposable `public.dg011_t06_intent` | See section 5 | **Database coordination protocol passed**, not integrated into application. |
| DG-011-T06-C4 | Write to disposable Windows temp file as simulated stale uploader | SHA-256 and size changed; see section 6 | **Unfenced filesystem mutation capability verified**, not an application exploit. |
| DG-011-T06-C5 | Overwrite stale Attempt A in distinct disposable attempt paths | A SHA-256 changed; B SHA-256 remained `9582A0BB…4DF788` | **Isolated pathname isolation passed**, not integrated ownership fencing. |
| DG-011-T06-C6 | Hold Attempt A with Windows non-delete-sharing handle; attempt deletion, release and retry | First delete `IOException` / `0x80070020`; retry succeeded; B unchanged. First hash preflight aborted before deletion. | **Isolated Windows sharing/retry behavior verified**, not an application recovery-worker test. |

Selected evidence provenance: local archives under `Documents\DocGrid-Evidence` were reported for T02/T03/T04/T05. T03 had `test-results.xml`, `test-source.diff`, and `base-commit.txt`. The working test file `apps/backend/src/test/java/com/codeforgelabs/docgrid/DocumentUploadTests.java` was locally modified; preserve it and its evidence before any checkout/reset. Evidence files, complete logs and hashes should be attached to the relevant review ticket after independent inspection; they are **not** embedded in this report. The local backend JAR hash was reported as `6AF10B8857381CC1D0AD89540591F799EA512A028E01F013970B36F223965ACA`, but build provenance was not established.

## 5. DG-011-T06-C3 — controlled PostgreSQL concurrency

**Fixture:** Disposable table `public.dg011_t06_intent(object_id uuid primary key, state text, fencing_token bigint, updated_at timestamptz)`, with `PROMOTED`, `COMMITTED`, `RECLAIMED` states. Both objects started at `PROMOTED`, token 1. Two independent `psql` sessions performed conflicting conditional `UPDATE` statements; the winner held its transaction open during `pg_sleep(5)`. The observer read `pg_stat_activity` and `pg_blocking_pids()`.

| Test object | Winner | Winner PID / result | Loser PID / wait | Loser result | Final committed row |
|---|---|---|---|---|---|
| `00000000-0000-0000-0000-000000000603` | Upload | `19075`, `UPDATE 1`, COMMIT | `19089`, `Lock/transactionid`, blocked by `{19075}` | `UPDATE 0`, COMMIT | `COMMITTED`, token 1 |
| `00000000-0000-0000-0000-000000000604` | Recovery | `19244`, `UPDATE 1`, COMMIT | `19252`, `Lock/transactionid`, blocked by `{19244}` | `UPDATE 0`, COMMIT | `RECLAIMED`, token 2 |

**Verified:** The loser waited for the winner's transaction, then its conditional predicate no longer matched after the winner committed. This is direct evidence of PostgreSQL row-update coordination under the tested ordering and isolation semantics. Earlier manual cases `...0601` and `...0602` also showed terminal-state and stale-token rejection, but did not capture both controlled overlaps.

**Not verified:** Integration with DocGrid's actual upload path, atomic coupling to file operations, long-lived lease behavior, crash durability, multi-node safety, or complete recovery. The experimental `public` table is not a Flyway migration and must not be described as an implemented product table.

## 6. DG-011-T06-C4 — filesystem boundary

**Fixture:** `%TEMP%\dg011-t06-c4-e366c5936f564307a77eaf44f12ace63\original.pdf` (disposable bytes, not a valid PDF). A PowerShell process with ordinary write access overwrote the file without consulting any DB fencing token.

| Measurement | Before | After |
|---|---|---|
| Bytes | 43 | 36 |
| SHA-256 | `95CA1C19565396578E343B27A665AEF333EAF4DB807E8A689B8E972494FE1E12` | `A74FD786E8281A2C6A6651877B6DA2C5B59A884A3EB2F353C96760A4E153FEDE` |
| Content | Original synthetic marker | `STALE-UPLOADER-WRITE` |

**Verified:** A database token is not an OS-enforced filesystem permission. **Limit:** This experiment did not use DocGrid, a real revoked token, a concurrent recovery process, or PostgreSQL. It proves a potential design hazard, **not a demonstrated application-level stale-write defect**.

**Additional 19 Dec evidence:** [Experiment notebook §§ K–L](engineering-experiments-2026-12-19.md) records exact C5/C6 fixture hashes, PowerShell/.NET handle flags, the aborted C6 preflight, HRESULT `0x80070020`, successful retry, and limitations. These are **FS SIMULATED**, not APP VERIFIED.

## 7. Architectural decision candidates (not approved/implemented)

**Option A — retain current best-effort compensation + documented manual reconciliation.** Smallest immediate change, but orphan/staging accumulation persists after crashes and a naive cleanup algorithm is unsafe.

**Option B — durable upload intent + attempt-specific immutable paths + explicit recovery.** Proposed stronger approach:
1. Register attempt identity and storage ownership durably **before** publishing or deleting bytes.
2. Stage/promote under attempt-unique paths; do not reuse a pathname while a stale process could still write it.
3. Use conditional database transitions and monotonically increasing fencing tokens to decide which attempt may publish a reference.
4. Publish committed metadata only after bytes are durably available; never report success before DB commit.
5. Reconcile abandoned attempts using recorded state, process/lease expiry and bounded grace periods; quarantine before deletion; recheck authoritative ownership and use idempotent retries.
6. Treat a filesystem deletion as a separate fallible operation. Prevent stale workers from mutating a path being reclaimed or reused; per-attempt names **alone do not** fence an old process from its own path.
7. Verify power-loss durability assumptions (file and directory sync, filesystem and platform semantics) separately from `ATOMIC_MOVE`.

**Tradeoff:** More schema/state-machine complexity and operational burden, but explicit recovery evidence and safer automation. A durable intent alone does not solve file deletion races. A crash between any DB and filesystem step still requires reconciliation.

**Decision pending:** Owner review and an ADR before introducing new schema, background scanner, deletion policy, retention/quarantine timing or API contract changes. This document is a research record, not implementation authorization.

## 8. Risk and verification backlog

| Priority | Question / required experiment | Current status |
|---|---|---|
| P0 | Reproduce T02 and T04 on a clean, pinned commit with saved stdout, test reports and exact fixture/hash; confirm no unrelated DB state | Historical local evidence; clean replay pending |
| P0 | Prove safe handling of transient in-flight promoted files, including a paused upload while recovery scans | Failure mode observed; safe recovery unimplemented |
| P0 | Establish filesystem ownership and stale-writer exclusion across reclaim, rename and delete; simulate process crash at each boundary | Not verified |
| P0 | Confirm ambiguous DB commit outcome never causes deletion of a committed original | Not verified end-to-end |
| P1 | Reconcile DG-009 duplicate-flag concurrent test, environment placeholder failure and any DG-010 fix; specify concurrency contract | Partially reproduced; unresolved |
| P1 | Bound cleanup retries, file descriptor/disk exhaustion, JDBC pool saturation, parser memory and upload latency; record actual measurements | Not benchmarked |
| P1 | Test startup/restart recovery, idempotency, quarantine, repeated crash, missing file, permission denied, disk full, cross-filesystem moves | Not verified |
| P1 | Update FR-002/T03 evidence and the actual milestone traceability only after reviewed implementation/test results | Pending |
| P2 | Stage 2 durable jobs, independent worker, messaging, search, Kubernetes, restore drill | Future milestones, not implied by DG-011-T06 experiments |

### Safety/liveness acceptance framing

- **Safety:** Never delete a committed object; never publish metadata for unavailable/incorrect bytes; stale workers cannot overwrite/delete a newer owner's object; do not treat an in-flight file as garbage.
- **Liveness:** An abandoned attempt eventually becomes identifiable and recoverable; retry or quarantine eventually reaches a stable state under restored dependencies; bounded disk growth is measured.
- **Auditability:** Record attempt ID, object ID, state, token, timestamps, recovery action and outcome without leaking document contents or credentials.
- **Reproducibility:** Every acceptance result must name commit, branch, environment, command, fixture, expected/actual outcome, log path and known limitations.

## 9. Engineering lessons and current disposition

- Prefer **observed wait graphs** (`pg_stat_activity`, `pg_blocking_pids()`) to inferring concurrency from elapsed time.
- Distinguish **test assertion failures**, **test setup failures**, **source-inferred risks**, **isolated simulations** and **verified application defects**.
- A healthy readiness probe proves dependencies are reachable at observation time; it does **not** prove all filesystem artifacts have been reconciled.
- A unique final storage key prevents path collisions but does not make DB/filesystem operations atomic or guarantee power-loss durability.
- PostgreSQL locks and fencing tokens protect **database transitions**; they do not automatically revoke a stale process's OS file handle.
- Keep experimental artifacts and local modifications separate from reviewed product changes. Do not claim passing tests that were not run against the documentation PR head.

**Overall:** M01 approved; M02 functionality present with important crash-consistency limitations; both database race orders experimentally passed; filesystem mutation hazard, attempt-path isolation and Windows deletion retry demonstrated in isolation; automated safe recovery and production-readiness **remain open**.

### Review request

1. Should crash-safe upload storage be an explicit M02 acceptance gate (FR-002/T03) before progressing, or a separately approved remediation with manual reconciliation as an interim operating constraint?
2. What observable ownership/liveness signal is sufficient to authorize safe cleanup when an uploader might still hold an open filesystem handle?

This is a documentation-only retrospective. It does not change `planning/backlog.csv`, `planning/traceability.csv`, normative SRS, runtime code, migrations or milestone approvals.
