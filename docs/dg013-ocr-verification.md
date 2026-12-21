# DG-013 / M06 OCR verification

Recorded 2026-12-22 02:24:03 +05:30. Owner acceptance and merge remain pending.

## Verified code and test evidence

- O1/O2: 9e3be01 (OCR routing and migration).
- O3: 6463178 (bounded PDF rendering and Tesseract).
- O4: f3f50d8 (isolated child JVM).
- O5 test commit: 2743f2ce4e5d0f1c9df44cb226e63735a01c7495.
- Local Windows development environment; packaged independent worker, disposable PostgreSQL and local S3-compatible storage.
- Focused T07: 2 passed, zero failures/errors/skips (reported wall time 1m 27s).
- Full regression: 338 passed, 0 failures, 0 errors, 0 skipped (reported wall time 4m 43s).
- Local Gradle XML reports checked before committing. Hosted CI not verified.

## Reproduce

From apps/backend, run:

    .\gradlew.bat test --tests "*IndependentOcrWorkerTests" --rerun-tasks
    .\gradlew.bat test --rerun-tasks

Use the project's documented local test prerequisites and synthetic documents.

## FR-010 / T07

The packaged external worker processes an image-only PDF with real OCR.
The integration test verifies stored output and its integrity metadata.
The crash-recovery test observes active OCR processing, forcibly terminates
the worker, verifies owner API status remains available, waits for natural
lease expiry, and lets a replacement worker complete the next attempt.
Stale ownership cannot renew or publish; the final result is authoritative.

## Limits and remaining gates

These are local functional and failure-recovery tests, not proof of arbitrary
host failure, universal descendant termination, production performance,
multi-host availability, or exactly-once distributed execution.
NFR-01 and NFR-02 retain their previous overall statuses.
Credential exposure review/rotation and post-rotation verification remain open.
Owner acceptance, remote integration and hosted CI are not claimed.
M06 functional verification passed; formal milestone closure is pending.

## Owner acceptance - 22 December 2026 IST

M06 accepted for local development scope.
Credential rotation explicitly deferred by the owner.
Production security readiness and hosted CI are not verified.
