# M02 durable upload recovery review

Date: 2026-12-20

Scope: DG-007 remediation | FR-002 | T03 | NFR-05

Architecture decision: [ADR-0003](adr/0003-durable-upload-lifecycle.md)

Status: Implementation and local regression verified.
Committed-head verification and PR review pending.

## Problem

An interrupted upload can leave filesystem artifacts without
committed document metadata.

A naive scanner cannot distinguish every legitimate in-flight
upload from an abandoned original.

The original investigation used experimental DG-011 identifiers.
Those identifiers do not denote completion of normative M04 DG-011.

## Implementation

| Component | Responsibility |
|---|---|
| DocumentUploadService | Register attempt, coordinate promotion and publish metadata |
| UploadAttemptRepository | Conditional lifecycle transitions, claims, fencing and retry state |
| UploadRecoveryCoordinator | Validate recovery ownership and coordinate filesystem cleanup |
| UploadRecoveryWorker | Discover bounded batches and isolate candidate failures |
| UploadRecoveryScheduling | Optional development-only periodic invocation |
| ObjectFileLock | Coordinate cooperating JVM threads and OS file-lock holders |
| LocalUploadStorage | Stage, promote, validate and reclaim generated object paths |
| Flyway V3 | Durable upload lifecycle schema |
| Flyway V4 | Recovery retry eligibility |
| Flyway V5 | Terminal recovery failure state |

## Transaction boundaries

1. Validate the storage root and register the durable attempt.
2. Acquire the object lock and validate the active staging claim.
3. Stream and validate the deterministic registered staging file.
4. Revalidate the claim inside the promotion transaction.
5. Promote the original and transition the attempt to READY.
6. Release the object lock before metadata publication.
7. Publish the attempt and metadata in a separate transaction.
8. Return HTTP 201 only after metadata transaction completion.

Recovery obtains a durable claim, acquires the object lock,
revalidates ownership and checks persisted object metadata.

Filesystem deletion is not rolled back by PostgreSQL.
Recovery must therefore tolerate an already absent original.

## Concurrency and failure verification

| Scenario | Observed result |
|---|---|
| Concurrent recovery claims | Exactly one winning claim in the tested race |
| Recovery waits for active promotion | Database lock wait and conditional transition verified |
| Publication commits before waiting recovery | Recovery rejected; original and metadata preserved |
| Recovery commits before stale publication | Publication rejected |
| Stale recovery worker after claim reassignment | Stale worker cannot execute deletion |
| Persisted metadata conflict | Original preserved; terminal failure recorded |
| Incorrect object identity | Recovery rejected |
| Injected deletion failure | Durable retry scheduled |
| Repeated deletion failures | Terminal state after fifth claim |
| Expired fifth claim | Terminalized without sixth claim |
| Failure following filesystem deletion | Subsequent recovery converges with missing original |
| Simulated backward timestamp movement | Updated timestamp remains nondecreasing |
| Scheduler disabled or outside dev | No scheduled invocation |
| Scheduler enabled | Repeated worker invocation verified |
| Automatic scheduled recovery | Real abandoned attempt reclaimed |
| Promotion claim rejection | HTTP 500 reproduced and corrected to 503 |

The publication-first test observed PostgreSQL blocking.
The recovery-first test established stale publication rejection
after recovery committed; it was not a concurrent overlap test.

The post-deletion failure test used injected exceptions, not
actual JVM termination.

## HTTP regression

The promotion claim-loss test initially returned HTTP 500.
All preceding metadata, filesystem and recovery-eligibility
assertions passed.

The application exception boundary was corrected to return
HTTP 503 without destructive cleanup by a stale uploader.

The same test subsequently passed.

## Complete backend regression

Date: 2026-12-20

Branch: feat/DG-011-durable-upload-lifecycle

Base commit: a865af0

Execution: modified working tree, before final documentation
and commit. This is not a clean committed-head verification.

Command from apps/backend:

    .\gradlew.bat test --rerun-tasks --no-daemon

Environment: Windows, Java 21, Spring Boot 4.2.0,
Gradle 9.9.3, Docker/Testcontainers PostgreSQL 17.12,
synthetic fixtures and temporary local storage.

| Test class | Tests passed |
|---|---:|
| DocGridApplicationTests | 4 |
| DocumentDuplicateRaceTests | 1 |
| DocumentUploadTests | 10 |
| LocalAvailabilityTests | 3 |
| LocalUploadStorageTests | 1 |
| ObjectFileLockTests | 4 |
| PostgreSqlMigrationTests | 5 |
| ScheduledUploadRecoveryIntegrationTests | 1 |
| UploadAttemptRepositoryTests | 24 |
| UploadRecoveryCoordinatorTests | 9 |
| UploadRecoverySchedulingTests | 4 |
| UploadRecoveryWorkerTests | 3 |
| UploadRecoveryWorkerUnitTests | 1 |
| Total | 70 |

Failures: 0
Errors: 0
Skipped: 0
Exit code: 0
Elapsed wall time: 52.2756915 seconds

Local report locations:

- apps/backend/build/test-results/test/
- apps/backend/build/reports/tests/test/

These results were observed before the final commit.
Record the exact committed head and clean verifier result
in the PR.

## Process-crash recovery verification

Date: 2026-12-20

Branch: test/DG-007-process-crash-recovery

Base commit: 5b7f2a741037fc8cac16ccb0d689cb0dfc8ba5e5

Scope: FR-002 / T03.

ProcessCrashRecoveryTests launches an independent executable
Spring Boot JVM against disposable PostgreSQL and temporary storage.
A PostgreSQL advisory-lock barrier identifies the metadata publication
window before the child JVM is forcibly terminated.

| Assertion | Observed result |
|---|---|
| Metadata transaction rollback | No committed object, document or version rows |
| Durable attempt state | READY |
| Original file after termination | Exists and matches uploaded bytes |
| Recovery after application restart | RECLAIMED |
| Recovery fencing token | 2 |
| Cleanup attempts | 1 |
| Original after recovery | Absent |
| Repeat upload | HTTP 201; duplicateDetected=false |
| Final metadata | One object, document and version |

### Execution evidence

- Initial targeted test: passed in 32 seconds.
- Clean full regression: 71 tests passed, zero failures, errors or skips.
- Clean regression build duration: 84 seconds.
- Five additional targeted executions: all passed.
- Build durations: 40, 43, 39, 43 and 36 seconds.
- Environment: Windows, Temurin JDK 21.0.10, Gradle 9.9.3,
  Spring Boot 4.2.0, Docker 29.1.3 and Testcontainers 2.0.5.

Reproduction from apps/backend:

    .\gradlew.bat clean test

    .\gradlew.bat test --tests "*ProcessCrashRecoveryTests" --rerun-tasks

The Gradle test lifecycle builds the executable JAR automatically.

### Limitations

- Lease expiry was accelerated through a fixture database update.
- The child JVM uses test-container superuser credentials.
- Five repetitions establish preliminary repeatability only.
- The advisory-lock waiter is observed in an isolated database.
- Only the selected metadata-publication crash window was tested.
- Host power loss and PostgreSQL process termination were not tested.
- Cross-process filesystem locking was outside this crash experiment.
- Results were obtained before committing this test change.
- Hosted CI execution remains deferred due to quota exhaustion.

## Cross-process filesystem lock verification

Date: 2026-12-20

Branch: test/DG-007-cross-process-file-lock

Base commit: 337e4e3

Scope: DG-007 / FR-002 / T03 / ADR-0003.

CrossProcessObjectFileLockTests launches independent JVMs
against a shared temporary local storage directory.
FileChannel.tryLock establishes OS-level contention before
the contender invokes ObjectFileLock.acquire.

| Scenario | Observed result |
|---|---|
| Same-object contention | Exclusive ownership |
| Different object IDs | Independent acquisition |
| Normal lock release | Waiting JVM acquires lock |
| Forced holder termination | Waiting JVM acquires lock |

### Execution evidence

- Initial targeted build: passed in 8 seconds.
- Five additional targeted builds: all passed.
- Build durations: 10, 10, 8, 9 and 9 seconds.
- Full clean regression: 73 tests passed.
- Failures: 0; errors: 0; skipped: 0.
- Full regression build duration: 135 seconds.
- Environment: Windows, Temurin JDK 21.0.10, Gradle 9.9.3.

Reproduction from apps/backend:

    .\gradlew.bat test --tests "*CrossProcessObjectFileLockTests" --rerun-tasks

    .\gradlew.bat clean test

### Limitations

- Cooperative processes on the tested local filesystem only.
- No network filesystem or multi-host guarantee.
- No integrated upload/recovery contention experiment.
- Bounded negative observation and explicit contention markers.
- Lock registry growth and lock-file retention remain open.
- Results precede committed-head verification.
- Hosted CI remains deferred.

## Ambiguous transaction outcome verification

Date: 2026-12-20

Branch: test/DG-007-ambiguous-commit

Base commit: f719a36

Scope: DG-007 / FR-002 / T03 / ADR-0003.

DocumentUploadTests.reconcilesAmbiguousCommitOutcome
uses the real Spring transaction manager and PostgreSQL.
A test-only decorator commits or rolls back the publication
transaction before throwing a synthetic TransactionSystemException.

| Scenario | Observed result |
|---|---|
| Commit followed by synthetic failure | Service reports 503 |
| Committed attempt | PUBLISHED |
| Committed original | Preserved and downloadable |
| Recovery of published attempt | Rejected |
| Rollback followed by synthetic failure | Service reports 503 |
| Rolled-back attempt | READY with original retained |
| Recovery before lease expiry | Rejected |
| Recovery after accelerated expiry | RECLAIMED |
| Recovered attempt token and cleanup count | 2 and 1 |

### Execution evidence

- Initial commit-only experiment passed in 35 seconds.
- Both parameterized cases passed in 29 seconds.
- Full clean regression: 75 tests passed.
- Failures: 0; errors: 0; skipped: 0.
- Clean regression build duration: 113 seconds.

Reproduction from apps/backend:

    .\gradlew.bat test --tests "*DocumentUploadTests.reconcilesAmbiguousCommitOutcome"

    .\gradlew.bat clean test

### Limitations

- Synthetic transaction-manager boundary exception.
- Actual JDBC transport-level acknowledgement loss remains unverified.
- Publication transaction identified by its five-second timeout.
- Upload service called directly; download verified through HTTP.
- Lease expiry accelerated through fixture database update.
- Client retry idempotency is outside this experiment.
- Results precede committed-head verification.

## Registered staging remediation

Date: 2026-12-20

Branch: test/DG-007-pre-registration-staging

Base commit: 0cff5e5

The original characterization reproduced an unregistered
staging artifact surviving process termination and scheduled recovery.
The owner approved registration before staging to close this gap.

| Scenario | Observed result |
|---|---|
| Registration INSERT blocked | No staging file created |
| Registered staging writer terminated | Staged bytes persist initially |
| Scheduled recovery after accelerated lease expiry | Registered staging reclaimed |
| Legacy anonymous staging artifact | Preserved |
| Existing deterministic staging path | Overwrite rejected |
| Directory at expected staging file path | Cleanup rejected |
| Recovery claims while uploader holds lock | File remains preserved |
| Stale uploader attempts promotion | Rejected with status 503 |
| Recovery after uploader releases lock | RECLAIMED |

The staging writer uses actual storage and lock classes in an
independent JVM. Its durable attempt is registered by the fixture.
The integrated contention test uses threads in one application JVM.

### Execution evidence

- Initial gap characterization passed in 17 seconds.
- Registered staging crash recovery passed in 15 seconds.
- Expired staging claim and storage safety tests passed in 12 seconds.
- Three additional combined executions passed in 27, 28 and 25 seconds.
- Clean full regression: 79 tests passed.
- Failures: 0; errors: 0; skipped: 0.
- Clean regression build duration: 73 seconds.

No database migration or API contract change was required.
Automatic reclamation remains restricted to the existing dev scope.
Results precede committed-head verification.

## Remaining verification

- Additional process-termination windows and natural lease expiry.
- Integrated upload/recovery contention across independent application JVMs.
- Power-loss durability and filesystem synchronization.
- Actual JDBC transport-level commit acknowledgement fault injection.
- Offline reconciliation of historical anonymous staging artifacts.
- Physical quarantine and retention.
- Connection-pool contention, lock accumulation and throughput.
- Backup and restore consistency.

No production readiness or full crash-safety claim is made.

## Owner decision

On 2026-12-20, the owner approved restricted development-only
automatic reclamation of unpublished upload artifacts,
the SRS clarification and ADR-0003.

M02 closure and PR merge remain separate review decisions.

## Independent learning exercise

Trace the execution when recovery deletes an original but
the database transaction fails before recording RECLAIMED.

Explain why a database rollback cannot restore the file,
why a later claim must receive a new fencing token, and
which locks and predicates prevent stale publication.

## Review questions

1. Can the current locking protocol be simplified without
   allowing stale filesystem mutation?
2. What measured contention or operational failure would
   justify changing the recovery architecture?
