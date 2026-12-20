# M02 milestone closure

Date: 2026-12-20

Status: Owner approved.

Implementation baseline: 3dc9fd2.

## Acceptance

- DG-007: Done.
- DG-008: Done.
- FR-001 through FR-004: Verified within the local development scope.
- T01 through T03: Supporting evidence recorded.
- Full backend regression: 80 tests passed.
- Failures: 0; errors: 0; skipped: 0.
- Clean committed-head verification: passed at
  0b7d26bf0428097faf53d0712403a0cf76904799.

## Evidence

- PR #24: durable upload lifecycle.
- PR #26: selected JVM crash recovery.
- PR #27: isolated cross-process filesystem locking.
- PR #28: simulated ambiguous transaction outcomes.
- PR #29: durable registration before staging.
- PR #30: controlled upload memory scaling.

See:

- dg007-upload-review.md
- dg008-document-access-review.md
- m02-upload-recovery-review.md
- 06-verification.md
- adr/0003-durable-upload-lifecycle.md

## Remaining verification obligations

| Obligation | Planned milestone |
|---|---|
| Concurrent upload resource contention and lock accumulation | M05 |
| Independent worker isolation | M06 |
| Natural lease expiry and integrated cross-JVM recovery | M09 |
| Actual JDBC acknowledgement loss | M09 |
| Legacy artifact reconciliation and retention policy | M09 |
| Hosted CI and CI-01 policy reconciliation | CI-01 / M10 |
| Power-loss durability and backup/restore consistency | M12 |

These are deferred investigations, not verified guarantees.

NFR-01 remains open for extraction limits and broader resource
policy verification. Production readiness is not established.

Automatic artifact recovery remains restricted to the approved
development scope. No externally exposed deployment is authorized.

## Owner decision

On 2026-12-20, the owner approved DG-008 acceptance and M02
closure with the recorded limitations, and authorized proceeding
to DG-009 under M03.

M03 introduces bounded synchronous native PDF text extraction.
It does not introduce durable jobs, OCR execution, Kafka,
distributed workers or Kubernetes.

The next acceptance gate is FR-005 / T04.
