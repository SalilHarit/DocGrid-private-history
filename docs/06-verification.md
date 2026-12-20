# Test strategy and acceptance evidence
Unit: pure rules, streaming hash, state transitions, processor selection, backoff and DAG validation. Integration: real PostgreSQL via Testcontainers, actual temporary file storage, PDFBox fixtures, migrations from empty DB. API: authentication/authorization, status codes, pagination, malformed payloads and limits. Contract: OpenAPI validation, later producer/consumer compatibility. End-to-end: upload -> extract -> job -> result -> search. Test deterministic synchronization barriers, not arbitrary sleeps; time-bound asynchronous tests and injected clock where possible. Generate synthetic fixtures only.

| Test ID | Requirement | Procedure and expected result |
|---|---|---|
| T01 | FR-001/002 | Verify a valid upload returns 201 with the correct digest and bytes. Reject malformed, oversized and non-PDF files without visible rows. Verify persistence rejects an invalid digest or byte count and a second reference to the same stored object. |
| T02 | FR-003/004 | Verify deterministic lists, denial of foreign IDs and document-scoped version selection. Upload identical bytes sequentially as two owners in one workspace. Verify distinct IDs, matching digests, a true flag for the second upload and the same flag on its list and detail responses. Verify the response omits the other owner's identity and matching IDs, and verify that a match confined to another workspace leaves the flag false. |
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

## M01 local verification

DG-005 covers the clean build and PostgreSQL migration portion of T14 for NFR-05. The reviewer runs verification on a Windows machine with JDK 21 and a reachable Docker Linux engine. GitHub stores the PR, commit and recorded result.

### Components and database isolation

```mermaid
flowchart LR
    GitHub["Private GitHub PR"]
    subgraph Local["Windows developer machine"]
        Verify["PowerShell verifier"]
        Gradle["Pinned Gradle Wrapper"]
        Scaffold["Scaffold tests<br/>Loopback HTTP and UTC"]
        Migration["Spring Boot migration test<br/>test-postgres profile"]
        Docker["Docker Desktop<br/>Linux engine"]
        TestDb["Disposable PostgreSQL 17.12<br/>docgrid_test"]
        Reports["Gradle test reports"]
        Verify -->|"Clean build"| Gradle
        Gradle --> Scaffold
        Gradle --> Migration
        Migration -->|"Testcontainers lifecycle"| Docker
        Docker -->|"Pinned image digest"| TestDb
        Migration -->|"Container-specific JDBC connection"| TestDb
        Gradle --> Reports
    end
    GitHub -->|"Check out the PR head"| Verify
    Reports -->|"Reviewer records commit and result"| GitHub
```

The migration test uses Spring Boot's `@ServiceConnection` to connect to its own container. It runs without a web server and uses the `test-postgres` profile. The separate scaffold tests start a loopback HTTP server and check health, anonymous access, UTC and the absence of a datasource.

### Execution and failure paths

```mermaid
sequenceDiagram
    actor Reviewer
    participant Verify as PowerShell verifier
    participant Gradle as Gradle Wrapper
    participant Test as Spring Boot and Testcontainers
    participant DB as Disposable PostgreSQL

    Reviewer->>Verify: Run from the PR checkout
    Verify->>Verify: Check clean Git tree, wrapper SHA-256 and Docker engine
    alt A preflight check fails
        Verify-->>Reviewer: Stop before Gradle starts
    else Preflight passes
        Verify->>Gradle: Run clean build for this commit
        Gradle->>Test: Run the PostgreSQL migration test
        Test->>DB: Start container and connect via ServiceConnection
        Test->>DB: Apply Flyway V1 during context startup
        Test->>DB: Check test database, V1 history and schema comment
        Test->>DB: Run Flyway again and assert zero migrations
        Test-->>Gradle: Report test result and stop container at context shutdown
        Gradle-->>Verify: Return build exit status
        alt Build passes
            Verify-->>Reviewer: Report success for the commit
        else Build fails
            Verify-->>Reviewer: Report failure and show the local report path
        end
    end
```

### Reproduce the checks

From the root of a clean checkout of the PR head, with Docker Desktop running Linux containers, run:

```powershell
.\scripts\verify-backend.ps1
```

| Check | Expected result |
|---|---|
| Clean checkout, expected wrapper and reachable Docker | The scaffold, migration, database constraint, and dev-profile tests pass. The final line names the verified commit. |
| The isolated dev-profile test stops and restarts its PostgreSQL container | Readiness switches from HTTP 200 to 503 and back to 200. Liveness stays HTTP 200 during the outage. |
| The dev-profile test requests Actuator metrics | HTTP 401 for an anonymous request. An authenticated request returns the JVM, HTTP request and Hikari pool meters. |
| Uncommitted change in a scratch checkout | The verifier stops before Gradle starts. |
| Wrapper JAR checksum differs from the pin | The verifier rejects the JAR before executing it. |
| Docker has no reachable Linux engine | The verifier stops before the build. |
| A Gradle test fails | The verifier reports a build failure. When Gradle produces test reports, they are in `apps/backend/build/reports/tests/` and `apps/backend/build/test-results/test/`. |

Record the commit, Windows/JDK/Docker versions, test counts, and report location in the PR. Local verification supplies the M01 build and migration evidence. It leaves the owner walkthrough and milestone approval to DG-006.

## M02 durable upload recovery verification

The DG-007 remediation extends FR-002/T03 with durable
attempt records, fenced recovery, guarded filesystem cleanup,
bounded retry and opt-in development scheduling.

The 2026-12-20 working-tree regression passed 70 tests
across 13 classes with no failures, errors or skips.

See [M02 recovery review](m02-upload-recovery-review.md)
for test inventory, commands, observed outcomes and limits.

A subsequent DG-007 process-crash experiment verified recovery
after forced JVM termination during metadata publication.
The clean working-tree regression passed 71 tests, and five
additional targeted executions passed.

Subsequent isolated cross-process filesystem lock tests verified
same-object exclusion, independent object locking, normal
release and forced-termination release.
The clean regression passed 73 tests and five additional
targeted executions passed.

Transaction-manager fault injection verified both committed
and rolled-back publication outcomes under a simulated ambiguous
transaction exception. Committed originals remain accessible;
unpublished originals are reclaimed after accelerated lease expiry.
The clean working-tree regression passed 75 tests.
Actual JDBC transport-level acknowledgement loss remains unverified.

The owner-approved registration-before-staging amendment
verified durable staging ownership, crash reclamation, preservation
of anonymous artifacts, collision rejection and expired-claim fencing.
The clean regression passed 79 tests, and three additional combined
staging recovery executions passed.

Natural lease expiry, power-loss durability, integrated
cross-process recovery contention and production readiness
remain unverified.
Clean committed-head verification remains required.

Normative M04 T05 and T06 remain unchanged.

## M02 upload memory scaling verification

UploadMemoryScalingTests supplies controlled end-to-end JVM
heap measurements for FR-002/T01.

Two independent executions observed median additional heap
of 15-16 MiB across approximately 1-49 MiB PDF fixtures.

The full regression passed 80 tests with no failures, errors
or skips. See dg007-upload-review.md for measurements,
reproduction commands and experimental limitations.

## M03 native text extraction verification

DG-009 implements FR-005/T04 within the development scope.

Native extraction, OCR-required classification, page and output
limits, cooperative deadlines, owner authorization, saturation
and temporary-file cleanup have supporting test evidence.

Full regression: 97 tests passed without failures, errors or skips.
See dg009-pdf-text-extraction-review.md for timing and limitations.


## DG-010 durable job verification

FR-006/T05 development verification passed on 2026-12-20.

Coverage includes owner-scoped job admission and status,
same-key replay, conflicting payload rejection, concurrent
submission, rollback after idempotency insertion failure,
database integrity constraints and accepted-job persistence
after forced JVM termination and restart.

Clean working-tree regression: 104 tests.
Failures: 0; errors: 0; skipped: 0.
Build duration: 92 seconds.

FR-007 and NFR-02 remain partially verified.
Clean committed-head verification remains required.

## DG-011 job lifecycle verification

Development-scope T06 verification passed on 2026-12-20.

The consolidated regression passed 257 tests across 30
classes with no failures, errors or skips.

Build duration: 189.308 seconds.

Coverage includes concurrent claims, bounded admission,
lease renewal, stale-worker fencing, retries, cancellation,
attempt-specific results and actual JVM crash recovery.

The consolidated crash experiment recovered in 59254 ms.
The earlier targeted experiment recovered in 59169 ms.

See [DG-011 review](dg011-job-lifecycle-review.md)
for experimental details and limitations.

FR-007 and NFR-02 remain partially verified.

Canonical committed-head verification passed at
ff90a7d79f29649bd68ba9b25792b2c8657c7d20.

- 257 tests across 30 classes.
- Zero failures, errors or skips.
- Aggregate test duration: 194.32 seconds.
- Third controlled JVM crash recovery: 59245 ms.

Owner acceptance granted on 2026-12-20.
CI-01 deferral explicitly accepted.

PR #35 merged at 2026-12-20T13:29:08Z.

Merge revision:
e1a19de2bb2f7c2227c4a346467773ae89498c12

See [M04 milestone closure](m04-owner-closure.md).

## DG-012 module and contention verification

- Eight architecture rules passed.
- Nine timestamp regression cases reproduced and fixed.
- Full working-tree regression: 274 tests across 31 classes.
- 5800 benchmark jobs completed with verified results.
- Two pre-fix unexpected retries; zero across 2000
  post-fix benchmark jobs.
- 360 measured mixed-workload foreground requests succeeded.
- No measured foreground capacity rejections.

See [DG-012 review](dg012-module-verification-review.md)
for configuration, metrics, defect evidence and limitations.

Final committed-head verification and owner acceptance pending.
