# M04 milestone closure

Date: 2026-12-20

Status: Owner approved; implementation merged.

## Acceptance

- DG-010: Done.
- DG-011: Done.
- FR-006 / T05: Verified within development scope.
- FR-008 / FR-009 / T06: Verified within development scope.
- FR-007: Partially verified.
- NFR-01 and NFR-02: Partially verified.
- PR #34 and PR #35 merged.
- 257 backend tests across 30 classes passed.
- Failures: 0; errors: 0; skipped: 0.

## Revision evidence

DG-010 merge:
ed75da8bb1688f1cfdc45177810209a66b5e31cd

DG-011 verified implementation:
ff90a7d79f29649bd68ba9b25792b2c8657c7d20

DG-011 merge:
e1a19de2bb2f7c2227c4a346467773ae89498c12

PR #35 merged at 2026-12-20T13:29:08Z.

## Concurrency and recovery evidence

- 1600 extraction admission attempts.
- Peak extraction admission: 2.
- Zero observed capacity violations or permit leaks.
- 240 successful lifecycle test executions across 10 runs.
- Three controlled JVM crash-recovery observations:
  59169 ms, 59254 ms and 59245 ms.
- Original document and logical job identity preserved.
- Replacement lease token selected as authoritative.

These are controlled development experiments, not
production throughput or recovery-time guarantees.

## Deferred obligations

- Incremental committed-unit progress: FR-007.
- Module boundaries and resource contention: M05.
- Earlier unexplained intermittent row-lock test failure:
  investigate during M05.
- Independent worker recovery and hard timeout: M06.
- Broker reliability and event delivery: M07.
- Orphan artifact reconciliation and retention: M09.
- Hosted CI: CI-01 / M10.
- Representative workload benchmarking and restore: M12.

Process-local admission limits do not establish
cluster-wide resource bounds.

Execution is not exactly-once. Only the committed result
reference is authoritative.

Filesystem power-loss durability remains unverified.

## Migration and rollback

V6 and V7 are forward-only migrations.

Preserve durable job records and attempt history.
Disable scheduling and quiesce active workers before
considering application rollback.

Review schema and application compatibility before rollback.

## Owner decision

On 2026-12-20 the owner approved DG-011, explicitly
accepted CI-01 deferral and authorized merging PR #35.

M04 is accepted within the recorded development scope.

No production readiness or external deployment is authorized.

M05 / DG-012 is the next proposed implementation milestone.

## References

- dg010-durable-job-submission-review.md
- dg011-job-lifecycle-review.md
- 06-verification.md
- 09-operations.md
- planning/backlog.csv
- planning/traceability.csv
- https://github.com/SalilHarit/DocGrid-private-history/pull/34
- https://github.com/SalilHarit/DocGrid-private-history/pull/35
- https://github.com/SalilHarit/DocGrid-private-history/pull/35#issuecomment-7887565629
