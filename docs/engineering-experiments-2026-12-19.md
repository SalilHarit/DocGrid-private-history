# Engineering experiment notebook — DG-009 / DG-011 (December 2026)

**Prepared:** 19 December 2026. **Baseline:** `247ee6d7f6f2ce40df89c367ee6a78b792b661bf`. **Purpose:** Preserve setup, controls, synchronization, actual observations, limits and replay guidance. Companion: [source audit](engineering-source-audit-2026-12-19.md), [progress](engineering-progress-verification-2026-12-19.md).

**Evidence provenance:** Historical user-supplied PowerShell/psql output and local test summaries from the audit session, cross-checked where possible against GitHub source. This notebook does **not** assert a fresh execution on the documentation branch. Local evidence archives and modified test files remain on the owner's machine and were not uploaded by this PR.

**Safety:** Only synthetic PDFs and isolated databases/temporary files. Do not run crash or deletion experiments on a production instance. Avoid committing credentials or `.env` files. The isolated test container described below is not the default Compose database.

## A. Environment and controls

| Item | Recorded value |
|---|---|
| OS / shell | Windows, PowerShell 5.1 |
| Java | Temurin 21.0.10+7 |
| Build | Gradle wrapper 9.9.3, Spring Boot 4.2.0 |
| PostgreSQL | 17.12; isolated container `docgrid-dg011-postgres-1` |
| Exact isolated container ID | `52fbffe55904b209c71f9095ab8fa7d1b0847b8e7322a5209c55a1a3531c0c77` |
| Database / host port | `docgrid` / 15433 |
| Local worktree | `C:\Users\salil\Downloads\DocGrid-engineering-handoff-v0.1\DocGrid-DG009-verification` |
| Local experimental branch | `test/DG-011-storage-consistency` |
| Baseline source SHA | `247ee6d7f6f2ce40df89c367ee6a78b792b661bf` |
| Locally modified test | `apps/backend/src/test/java/com/codeforgelabs/docgrid/DocumentUploadTests.java`; SHA-256 `AF8EF7A02167AB0130E1CA7F4C4F9034C66ECBC8FC9E459A0243221C09DA697B` |
| Locally used backend JAR | SHA-256 `6AF10B8857381CC1D0AD89540591F799EA512A028E01F013970B36F223965ACA`; build provenance **unverified** |

Do not reset/clean the experimental worktree until uncommitted tests and evidence have been backed up and reviewed. The local branch name may not exist on GitHub.

## B. Evidence grading

- **APP VERIFIED:** Ran actual DocGrid process or targeted test and observed filesystem/DB/HTTP behavior in the local lab.
- **DB VERIFIED:** Ran isolated PostgreSQL sessions and observed transaction blocking/final states; no app integration.
- **FS SIMULATED:** Ran a disposable OS-file mutation simulation, not DocGrid.
- **SOURCE:** Derived from code and migration, without independent dynamic reproduction.
- **FAILED/INCONCLUSIVE:** Test assertion failure, environment failure or incomplete control.
- **PROPOSED:** Future protocol/experiment; never label it a passing test.

## C. DG-009 duplicate classification / upload tests

### C1. Two first-time concurrent uploads

**Question:** With identical bytes uploaded concurrently by different dev users sharing a workspace, does exactly one committed version record `duplicate_detected_at_upload=true`?

**Source:** [`DocumentUploadTests.java`](../apps/backend/src/test/java/com/codeforgelabs/docgrid/DocumentUploadTests.java), method `concurrentIdenticalUploadsPreserveDuplicateClassification` (main SHA, around lines 116–193).

**Method:** Two HTTP clients, two executor threads, `CountDownLatch ready/start` barrier, two distinct names `concurrent-a.pdf` and `concurrent-b.pdf`, identical bytes. Inspect HTTP responses, boolean flags and persisted metadata.

**Observed in an earlier local run:** Assertion `Exactly one of two first-time uploads should be classified as a duplicate`: **expected 1L, observed 0L**, reported at line 169 of the locally modified test. This is a test failure, not proof of the exact cause or a generalized runtime guarantee. Main has a transaction-scoped advisory lock; investigate whether test source, branch, environment, upload status, or lock timeout differed.

**Next controlled replay:** Capture exact `git rev-parse HEAD`, `git diff`, Gradle command, both HTTP status codes, both response bodies, committed `stored_object/document/document_version` rows, `pg_stat_activity`, `pg_locks`, and whether both uploads reached commit. Rerun the specific test with `--rerun-tasks` against a disposable database and record full JUnit XML. Do not claim the race is root-caused before those artifacts exist.

### C2. Independent race reproduction failed at startup

**Source:** [`DocumentDuplicateRaceTests.java`](../apps/backend/src/test/java/com/codeforgelabs/docgrid/DocumentDuplicateRaceTests.java), method `concurrentFirstUploadsCanBothPersistAsNonDuplicates`.

**Observed:** `ApplicationContext` failed to load: `PlaceholderResolutionException: Could not resolve placeholder 'DOCGRID_DEV_PASSWORD'`. The race test body was not reached; result **INCONCLUSIVE**, not a passing/failing duplicate-race reproduction.

**Correction:** Set an isolated dev password in the test process environment or provide a test-scoped property; do not commit a secret or weaken production security. Then rerun and capture SQL/HTTP outcomes.

### C3. Existing source tests (not newly executed by this notebook)

`DocumentUploadTests` also defines: sequential workspace match, advisory-lock timeout and recovery, invalid/unauthenticated input, DB failure cleanup, unavailable private storage, owner-scoped listing/download, latest-version selection, and missing-original behavior. `LocalUploadStorageTests` covers staging allocation; `PostgreSqlMigrationTests` covers V2 constraints and role grants. These are **test inventory**, not claims of a fresh pass.

## D. DG-011-T02 — crash between filesystem promotion and DB commit

**Question:** Can a crash leave a promoted original with no committed DB metadata?

**Control:** Isolated PostgreSQL and private storage root; synthetic valid PDF. Block the metadata transaction via the workspace/digest advisory lock in a separate DB session; allow application to stage/validate/promote and wait before commit. Observe the promoted path, then forcibly terminate the JVM, release blocker and restart.

**Recorded run:** JVM PID `6396` killed; restarted as PID `11288`. Object UUID `93f98434-facb-46c0-8526-041f7a7b0a9c`. Original size **346 bytes**. SHA-256 `E6719DC8E277ACB28C57A5D64D2B273A1544206C8D003C729AA1F8B090F54394`.

| Observation | Before/after |
|---|---|
| Promoted `UUID/original.pdf` | Exists after JVM kill |
| `docgrid.stored_object` matching object | 0 |
| `docgrid.document` matching upload | 0 |
| `docgrid.document_version` matching object | 0 |
| Restart readiness | HTTP readiness returned `UP` |
| Promoted orphan after restart | Still present |

**Result: APP VERIFIED.** Promotion and metadata commit are not crash-atomic in the exercised window. Startup readiness is not reconciliation. This is a **JVM kill**, not a power-loss/fsync test. Do not infer frequency in production.

**Replay assertions:** (1) file exists and hash matches; (2) DB reference counts are all zero; (3) file survives clean restart; (4) no unrelated objects affected. Use a barrier/held lock to establish ordering, not an arbitrary sleep.

## E. DG-011-T03 — in-flight promoted file looks orphaned

**Question:** Is `exists on disk AND no committed DB reference` sufficient evidence for deletion?

**Method:** Hold advisory lock while an otherwise valid upload has already promoted its file. Query DB from independent session (cannot see uncommitted metadata), inspect filesystem, then release lock and let request finish.

| Stage | Filesystem | Committed DB reference | HTTP |
|---|---|---|---|
| Blocked in-flight upload | Promoted original exists | 0 | Request pending |
| After release | Original exists | 1 | HTTP 201 |

**Observed:** Temporary unreferenced file while upload was active, followed by successful HTTP 201 and committed metadata. A targeted local Gradle test was reported `BUILD SUCCESSFUL`. Local archive was reported to include `test-results.xml`, `test-source.diff`, `base-commit.txt`.

**Result: APP VERIFIED.** A scanner relying only on absence of a committed DB row can falsely classify a healthy in-flight upload as orphaned. **No destructive cleanup scanner was run**. A grace period alone reduces risk but is not a proof of inactivity under stalled/slow uploads.

## F. DG-011-T04-A — forced termination during staging

**Question:** Does a JVM crash leave a staging artifact that ordinary `finally`/`AutoCloseable` cleanup cannot remove?

**Method:** Stream synthetic upload into `.upload-*.part`, terminate JVM before normal close, inspect private root.

**Observed:** Abandoned `.upload-*.part`, **4,096 bytes**, SHA-256 `267E5D2BB42138BDF23CCB5FBDEA09385169DE4C686F7C12034CCD7BB0C6899D`.

**Result: APP VERIFIED.** Normal exception/finally cleanup is not crash recovery. The artifact is a staged partial file, not a committed original.

## G. DG-011-T05-A — restart does not reconcile staged file

**Question:** Does the application startup remove or quarantine the stranded `.part` from T04?

**Method:** Record path, hash and size before start; restart application against the same storage root; compare after readiness.

**Observed:** `ArtifactSurvivedShutdown=True`; the **4,096-byte** staged file remained, and matching metadata counts were zero. Reported evidence archive SHA-256 `1AB845412C53E87519AD2695777555AA6B75D3C9FB23973B1E3A4A49EE0A5862`.

**Result: APP VERIFIED for this startup.** Does not prove that no manual or future maintenance path could ever clean the file. No automatic cleanup observed.

## H. DG-011-T06-A — unsafe naïve orphan predicate

**Predicate under examination:**

```text
candidate := file_exists(final_path) AND NOT EXISTS(committed_db_reference)
```

**Counterexample:** T03's paused but valid upload satisfies this predicate. If a recovery process deletes every candidate, it can delete bytes that an active upload is about to commit.

**Result:** **Design safety violation inferred from verified T03 state**; no destructive recovery test was performed. Required invariant is stronger: only reclaim an attempt after durable ownership/liveness has been resolved and stale mutation is excluded.

## I. DG-011-T06-C3 — SQL fencing and race-order experiments

**Question:** Do conditional state transitions serialize conflicting upload/recovery decisions under PostgreSQL `READ COMMITTED`?

**Disposable fixture** (not product schema; do not mistake for Flyway migration):

```sql
CREATE TABLE public.dg011_t06_intent (
  object_id uuid PRIMARY KEY,
  state text NOT NULL CHECK (state IN ('PROMOTED','COMMITTED','RECLAIMED')),
  fencing_token bigint NOT NULL CHECK (fencing_token > 0),
  updated_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
```

Initialize each synthetic UUID with `state='PROMOTED', fencing_token=1`. Upload transition:

```sql
BEGIN;
UPDATE public.dg011_t06_intent
SET state='COMMITTED', updated_at=clock_timestamp()
WHERE object_id=:object_id AND state='PROMOTED' AND fencing_token=1
RETURNING object_id, state, fencing_token;
-- Hold transaction open while observer checks the loser is blocked.
COMMIT;
```

Recovery transition:

```sql
BEGIN;
UPDATE public.dg011_t06_intent
SET state='RECLAIMED', fencing_token=fencing_token+1,
    updated_at=clock_timestamp()
WHERE object_id=:object_id AND state='PROMOTED'
RETURNING object_id, state, fencing_token;
-- Hold transaction open while observer checks the loser is blocked.
COMMIT;
```

**Synchronization:** Two independent `psql` sessions. Winner executes `UPDATE` then remains inside transaction during `pg_sleep(5)`. Loser attempts conflicting `UPDATE`. Third session observes `pg_stat_activity.wait_event_type`, `wait_event` and `pg_blocking_pids(loser_pid)`. Only after observation does the winner commit; loser resumes and reports `UPDATE 0`. Query final state in a fresh transaction.

| Order | Object suffix | Winner | Winner PID | Loser PID | Observed wait | Winner / loser result | Final state |
|---|---|---|---|---|---|---|---|
| Upload first | `...0603` | Upload | 19075 | 19089 | `Lock/transactionid`, blocked by `{19075}` | `UPDATE 1` / `UPDATE 0`, both COMMIT | `COMMITTED`, token 1 |
| Recovery first | `...0604` | Recovery | 19244 | 19252 | `Lock/transactionid`, blocked by `{19244}` | `UPDATE 1` / `UPDATE 0`, both COMMIT | `RECLAIMED`, token 2 |

**Result: DB VERIFIED, both orders.** The loser waits on the winner's transaction and rechecks its conditional predicate; after the winner commits, it cannot perform the competing transition.

**Earlier manual checks:** `...0601` finished `COMMITTED` token 1 and stale recovery affected 0 rows. `...0602` finished `RECLAIMED` token 2; stale upload affected 0 rows twice. One blocking session had PID `11799` `idle in transaction`; this was less controlled evidence than the two later `pg_blocking_pids` runs.

**Limitations:** Isolated `public` table, not DocGrid migration, no filesystem side effect, no lease expiry or process crash, and no proof of integrated recovery. RowExclusiveLock on a table alone does not prove tuple-level blocking; the observed `pg_blocking_pids` and transaction-ID wait are the decisive evidence.

**Safe replay:** Use new synthetic UUIDs, `psql -X -v ON_ERROR_STOP=1`, explicit BEGIN/COMMIT and separate sessions; capture stdout/stderr, PIDs, blockers, final state. Prefer a controlled barrier over `pg_sleep` for automated CI. Cancel/rollback only your test sessions; do not terminate unrelated DB backends.

## J. DG-011-T06-C4 — database fencing does not constrain OS writes

**Question:** Does a token stored in PostgreSQL stop a stale process with filesystem write permission?

**Method:** Create a disposable Windows temp file named `original.pdf` containing a synthetic marker. In a separate, deliberately **unfenced** PowerShell operation overwrite it with `STALE-UPLOADER-WRITE`, then measure bytes and SHA-256. This did not invoke DocGrid or use a real token.

| Field | Before | After |
|---|---|---|
| Size | 43 bytes | 36 bytes |
| SHA-256 | `95CA1C19565396578E343B27A665AEF333EAF4DB807E8A689B8E972494FE1E12` | `A74FD786E8281A2C6A6651877B6DA2C5B59A884A3EB2F353C96760A4E153FEDE` |
| Content | Synthetic original marker | `STALE-UPLOADER-WRITE` |

**Result: FS SIMULATED.** OS file mutation succeeded because it had ordinary write permission. The DB fencing token has no inherent effect on `Files.write` or a preexisting file handle. **Not** proof that the current DocGrid application overwrites its originals; current UUID-based keys reduce accidental collision. It motivates an integrated ownership/fencing test before cleanup or path reuse.

## K. DG-011-T06-C5 — attempt-path isolation (19 December 2026)

**Question:** If an obsolete attempt continues writing to its own pathname, do distinct attempt-specific directories prevent that particular write from changing a newer attempt's bytes?

**Environment:** Windows PowerShell 5.1; disposable root `C:\Users\salil\AppData\Local\Temp\dg011-t06-c4-e366c5936f564307a77eaf44f12ace63`. This reused the **synthetic** C4 temp root, not the DocGrid application storage directory. Created `attempt-A/original.pdf` and `attempt-B/original.pdf` using `[System.IO.File]::WriteAllText` with respective contents `ATTEMPT-A-TOKEN-1` and `ATTEMPT-B-TOKEN-2`. The labels 'stale token 1' and 'current token 2' were **conceptual**, not checked against PostgreSQL.

**Baseline:** Both paths created, with `RESULT=ATTEMPT_PATHS_CREATED`.

| Fixture | SHA-256 before | SHA-256 after |
|---|---|---|
| Attempt A | `B574464AFF970579DF1F3871B9C00EBF4E6DA76546DFD5D4D73616CB99A3A4D8` | `628AA2B1B398A50AACCF7530F12C5354EEC089509920193FFAAE899B8CF7903F` |
| Attempt B | `9582A0BB4138604A89B36B5831BAFC4C2D48316EAD42209C4440F878544DF788` | `9582A0BB4138604A89B36B5831BAFC4C2D48316EAD42209C4440F878544DF788` |

**Procedure:** Assert both baseline hashes; overwrite **only** Attempt A via `[System.IO.File]::WriteAllText($fileA, "STALE-UPLOADER-A-AFTER-OWNERSHIP-REVOKED")`; recompute hashes; assert A changed and B unchanged.

**Actual stdout:** `RESULT=ATTEMPT_PATH_ISOLATION_PASSED`. A's SHA-256 changed; B's remained identical.

**Result: FS SIMULATED — PASS for the bounded pathname-isolation claim.** Writing A did not change B in this setup. **Not established:** real ownership revocation, access control, protection against a process deliberately opening B's pathname, Windows hard-link/reparse-point attacks, shared-path aliases, or application-level filesystem fencing. No DocGrid service, PostgreSQL transition or concurrency was involved.

## L. DG-011-T06-C6 — Windows sharing violation and retry (19 December 2026)

**Question:** Can a recovery-style delete fail while another process holds a non-delete-sharing handle, and succeed after that handle is released without affecting a distinct attempt?

**Fixture:** Reuse C5 paths after its mutation. Expected A SHA-256 `628AA2B1B398A50AACCF7530F12C5354EEC089509920193FFAAE899B8CF7903F`; expected B SHA-256 `9582A0BB4138604A89B36B5831BAFC4C2D48316EAD42209C4440F878544DF788`.

**Handle holder:** Separate PowerShell process **PID 26148**, opened Attempt A with:

```powershell
$stream = [System.IO.File]::Open(
    $fileA,
    [System.IO.FileMode]::Open,
    [System.IO.FileAccess]::ReadWrite,
    [System.IO.FileShare]::ReadWrite
)
# Wait for operator input; finally: $stream.Dispose()
```

Holder printed `HANDLE_OPEN=True`, `PROCESS_PID=26148`, `SHARE_MODE=ReadWrite (Delete not permitted)`. The operator kept the handle open while running deletion in another PowerShell process.

**Aborted first preflight (recorded, not counted as deletion test):** The first deletion script tried `Get-FileHash` on A *after* the holder opened it. PowerShell returned a file-in-use error, and the script threw `Attempt A baseline mismatch. Aborting.` **before reaching `File.Delete`**. The error demonstrates a conflicting read-open attempt, not a deletion result. Revised preflight checked A's existence and B's known SHA-256, without reopening A for hashing.

**Deletion under contention:** The revised script called `[System.IO.File]::Delete($fileA)` and caught `System.IO.IOException`.

```text
RECOVERY_DELETE_ATTEMPT=True
DELETE_RESULT=BLOCKED_BY_IO_EXCEPTION
EXCEPTION_TYPE=System.IO.IOException
HRESULT=80070020
ATTEMPT_A_EXISTS=True
ATTEMPT_B_EXISTS=True
HASH_B=9582A0BB4138604A89B36B5831BAFC4C2D48316EAD42209C4440F878544DF788
```

`0x80070020` is the Windows sharing-violation HRESULT. **After the operator released the holder's handle**, the retry script validated both hashes and invoked `[System.IO.File]::Delete($fileA)` again:

```text
RETRY_DELETE_SUCCEEDED=True
ATTEMPT_B_EXISTS=True
HASH_B=9582A0BB4138604A89B36B5831BAFC4C2D48316EAD42209C4440F878544DF788
```

**Result: FS SIMULATED — PASS.** On this Windows fixture, deletion was blocked by an incompatible open handle and later succeeded once contention ended. B was preserved in both observations. The provided retry output implies the handle was no longer blocking; it does **not** include a separate pasted `HANDLE_RELEASED=True` line from PID 26148, so that specific log line is not claimed as captured.

**Architectural inference (not implemented):** Distinguish durable reclamation authorization from physical deletion completion; treat transient sharing violations as retryable, observe failed cleanup, and verify absence before marking cleanup complete. Never equate a database fencing transition with an OS-level guarantee that bytes were deleted. This test deliberately used .NET `FileShare.ReadWrite` on Windows; it does **not** establish Java/PDFBox file-open flags, Linux unlink behavior, DocGrid cleanup-worker behavior, or crash-safe integrated recovery.

**Minimal replay order:** (1) Create unique A/B fixture paths and record SHA-256; (2) mutate A and assert B unchanged (C5); (3) hold A open in process 1 with no delete-sharing; (4) call `File.Delete(A)` from process 2, capture exception and verify B; (5) dispose process 1 handle; (6) retry deletion and verify A absent, B unchanged. Never run against product storage.

## M. Cross-experiment causal map

```mermaid
flowchart TD
  A[Stage temp file] --> B[PDF validation]
  B --> C[Promote UUID/original.pdf]
  C --> D[Acquire DB transaction and advisory lock]
  D --> E[Insert metadata and commit]
  A -->|JVM crash| F[T04: abandoned .part]
  F --> G[T05: survives restart]
  C -->|JVM crash before commit| H[T02: promoted orphan]
  D -->|blocked while active| I[T03: promoted file but 0 committed rows]
  I --> J[T06-A: naive scanner false positive]
  K[C3: DB conditional state and fencing] --> L[One SQL winner, loser UPDATE 0]
  L --> M[No automatic OS fencing]
  N[C4: unfenced temp-file overwrite] --> M
  O[C5: attempt-specific path isolation] --> P[Stale write to A leaves B unchanged]
  Q[C6: open Windows handle] --> R[Delete sharing violation then successful retry]
```

**Combined conclusion:** Current best-effort cleanup covers some ordinary exception paths but cannot guarantee recovery after process death. SQL row locks/CAS are necessary tools for a recovery state machine but insufficient for filesystem ownership. Correct cleanup needs both a durable decision protocol and safe handling of active/stale file writers.

## N. Missing experiments and acceptance gates

1. **Reproducible artifacts:** Pin exact Git commit, modified-test diff, JAR provenance, fixture bytes/hash, JUnit XML, application logs, DB snapshots and filesystem inventory. Local evidence should be preserved without committing secrets.
2. **Crash matrix:** Before stage; mid-stage; after stage; during validation; before/after promote; before/after DB BEGIN; after each INSERT; during COMMIT acknowledgement; after commit before HTTP 201; during delete/quarantine. Distinguish SIGKILL from host power loss.
3. **Concurrent reconciliation:** Pause active upload, run recovery in dry-run; prove no committed or in-flight file deleted. Run both winner orders and a crashed winner.
4. **Stale filesystem writer:** Hold a file handle open, revoke DB ownership, attempt write/rename/delete under proposed path protocol, verify old attempt cannot affect committed path.
5. **Negative storage:** disk full, ACL denial, missing original, wrong size, wrong hash, symlink/reparse point, cross-filesystem atomic move unsupported, antivirus file lock, cleanup retry failure.
6. **Resource tests:** Concurrent multipart uploads, PDFBox CPU/heap, Hikari pool 5 and lock wait, disk accumulation and recovery scan costs; report p95/throughput/errors on named hardware.
7. **Security and operations:** Verify least privilege, owner isolation, no document contents in logs, audit events, backup+restore of DB **and** bytes.
8. **Milestone decision:** Update normative FR-002/T03 and backlog only after owner review; experimental prefix DG-011-Txx is not completion of future M04 DG-011.

## O. Reproduction record template

```text
Experiment ID:
Question / hypothesis:
Code commit and worktree status:
JDK / Gradle / OS / Docker / PostgreSQL:
Isolated DB / container ID / storage root:
Fixture creation command and SHA-256:
Setup and barriers (exact SQL / command):
Actions and ordering:
Observed HTTP / SQL / filesystem output:
Assertions and result (PASS / FAIL / INCONCLUSIVE):
Classification (APP VERIFIED / DB VERIFIED / FS SIMULATED / SOURCE):
Artifacts and checksums:
Known limits / confounders:
Cleanup / retained evidence:
Reviewer / decision:
```

**Decision requested:** Review whether to keep manual reconciliation as a documented interim limitation or approve a dedicated durable upload-intent and safe recovery design. No destructive cleanup automation should be deployed based on the naïve orphan predicate.
