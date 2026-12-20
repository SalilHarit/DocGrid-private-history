# DG-011 durable job lifecycle review

Date: 2026-12-20

Status: Owner accepted; committed-head verified.
PR #35 merged on 2026-12-20.

## Scope

M04 / DG-011 / FR-008 / FR-009 / T06 / NFR-02.

Extends DG-010 durable submission with bounded asynchronous
execution, transactional claims, lease renewal, retries,
cooperative cancellation and authoritative result selection.

## Problems addressed

- Concurrent workers competing for the same durable job.
- Unbounded processing admission and resource contention.
- Abandoned execution after JVM termination.
- Stale workers attempting to publish conflicting results.
- Cancellation competing with successful completion.
- Processing failures requiring different retry policies.

## Architecture

PostgreSQL remains authoritative for job state.

Short READ COMMITTED transactions claim eligible jobs
using row-level locking and FOR UPDATE SKIP LOCKED.

Each attempt receives a unique lease token.
Lifecycle transitions validate current ownership and
lease validity using the database clock.

PDF processing occurs outside the claim transaction.

A bounded Java executor controls outstanding work.
A shared semaphore controls synchronous and asynchronous
extraction admission.

Dedicated scheduling threads dispatch jobs, recover
expired attempts and renew active leases.

Attempt-specific filesystem paths isolate result artifacts.
Atomic file publication precedes conditional database
completion. Only the committed result reference is authoritative.

Cancellation is cooperative rather than forced thread termination.

## Alternatives considered

- Unbounded executors: rejected due to uncontrolled resource demand.
- Process-local job state: rejected due to restart limitations.
- Long transactions spanning PDF processing: rejected due to
  connection occupancy and prolonged locking.
- Shared mutable result paths: rejected due to stale-writer risk.
- External broker: deferred to M07.

## Verification

Environment:

- Windows developer machine.
- Eclipse Temurin JDK 21.0.10.
- Gradle 9.9.3.
- Docker Linux engine.
- Disposable PostgreSQL Testcontainers fixtures.

Base revision:
ed75da8bb1688f1cfdc45177810209a66b5e31cd

Command:

    .\gradlew.bat --no-daemon clean build --console=plain

The observed run additionally enabled compiler checks
-Xlint:deprecation, -Xlint:unchecked and -Werror
through a temporary Gradle initialization script.

Results:

- 257 tests across 30 test classes.
- Zero failures, errors or skips.
- Build duration: 189.308 seconds.
- DG-010 baseline: 104 tests.
- Net increase: 153 tests.

## Concurrency experiments

Shared extraction capacity:

- 16 concurrent callers over 100 rounds.
- 1600 total admission attempts.
- 200 accepted and 1400 rejected.
- Peak admission: 2.
- Both permits restored.

Executor contention:

- 16 callers.
- 2 submissions and 14 rejections.
- Peak outstanding execution: 2.

Integrated pipeline:

- Two active jobs and one queued job.
- Three successful jobs across three attempts.
- Worker and extraction permits restored.

Active cancellation:

- RUNNING to CANCEL_REQUESTED to CANCELLED.
- One attempt and no authoritative result reference.
- Stale completion rejected.
- Both worker and extraction permits restored.

## Process crash recovery

The actual application JVM was forcibly terminated
after attempt-specific result publication but before
successful completion was committed.

The replacement JVM recovered the expired attempt.

Observed recovery durations:

- Targeted experiment: 59169 ms.
- Consolidated regression: 59254 ms.
- Committed-head regression: 59245 ms.

The original document remained intact.
The replacement attempt succeeded.
The previous attempt was marked EXPIRED.
The authoritative result reference identified the new token.
Same-key submission replay returned the original job identity.

These are three controlled observations, not an SLA.

## Limitations

- No exactly-once execution guarantee.
- No filesystem power-loss durability guarantee.
- Attempt artifacts may remain after failed or stale execution.
- Orphan-result reconciliation and retention are deferred.
- PDF deadlines and cancellation are cooperative.
- Graceful shutdown cannot forcibly terminate arbitrary
  blocked processing or database operations.
- Sustained throughput and resource contention remain unmeasured.
- Independently deployed worker recovery remains unverified.
- Integration database fixtures use container credentials.
- Development authentication and deployment scope only.
- An earlier intermittent row-lock test failure was not
  conclusively explained; subsequent repetitions passed.
- OpenAPI 3.0.3 specification validation passed using openapi-spec-validator 0.7.2. Runtime contract conformance is not exhaustively verified.
- Hosted CI remains deferred under CI-01.

## Migration and rollback

V7 extends the durable job schema and attempt history.

Do not rewrite an applied migration or drop job history.
Disable scheduling before investigating operational failures.

Application rollback requires compatibility review and
quiescence of active workers. Do not assume that a V6-era
application understands every V7 lifecycle state.

Preserve database records and attempt-specific artifacts.

## Owner review

Confirm understanding of:

1. Claim transaction boundaries and SKIP LOCKED.
2. Lease ownership and stale-worker fencing.
3. Executor and extraction capacity limits.
4. Retry classification and cooperative cancellation.
5. Filesystem publication versus database authority.
6. Recovery guarantees and remaining failure modes.

Owner acceptance granted on 2026-12-20.

Canonical verification command:

    .\scripts\verify-backend.ps1

Verified commit:
ff90a7d79f29649bd68ba9b25792b2c8657c7d20

- 257 tests across 30 classes.
- Zero failures, errors or skips.
- Aggregate test duration: 194.32 seconds.
- Third controlled crash recovery: 59245 ms.
- Original document and logical job identity preserved.
- Replacement attempt selected as authoritative.

PR #35 merged at 2026-12-20T13:29:08Z.

Merge revision:
e1a19de2bb2f7c2227c4a346467773ae89498c12

Owner explicitly accepted CI-01 deferral and the documented
development-scope limitations. Hosted CI was not passed.

See m04-owner-closure.md.
