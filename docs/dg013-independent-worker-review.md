# DG-013 independent worker review

## M06 G02 decision

The owner accepted G02 on 20 December 2026 (IST) after the full regression passed.
DG-013 remains in progress. FR-010/T07 still requires a separately deployed
worker and recovery verification. G03 has not started.

## Scope and design

The executor, worker and heartbeat use JobCoordinationPort. The worker uses
ReservedDocumentExtraction for version-bound extraction. JobClaim and Extraction
are application records. The existing repository and extraction service implement
the interfaces. Lease checks, transaction boundaries and capacity ownership remain
unchanged. No schema, authentication or external API changes were required.

ProcessingFailure carries a domain code and disposition. The dev MVC adapter
maps the code to an HTTP status and delegates to the qualified resolver.
Lazy injection breaks the startup cycle and preserves Spring's problem details
handling. A standalone mapper remains an alternative if advice ordering changes.
The observed 422 and 503 requests each invoked the adapter once before Spring's
problem details handler resolved the mapped exception. The observed ownership
404 went directly to Spring's handler.

## Regression evidence

The initial clean build after the startup fix had 10 failures in 274 tests.
Nine assertions still expected HTTP exceptions. Service tests now check domain
codes, including a corrected version lookup fixture. HTTP tests are unchanged.

The isolated heartbeat probe reproduced one failure in ten runs. After the JVM
slept for 1.5 seconds, PostgreSQL still measured 0.913 seconds of lease time
remaining. The revised test waits up to 2.75 seconds for PostgreSQL to report
both a blocked waiter and an expired lease before committing. It retains the
renewal rejection and recovery assertions. All ten revised probe runs passed.
The temporary probe was removed before the full regression.

From `apps/backend`, run `.\gradlew.bat --no-daemon build --rerun-tasks` with
JDK 21 and Docker. The local run completed in 3m 16s with 274 passed, zero
failed, zero errors and zero skipped. The XML reports include 9 extraction
service tests, 28 document upload and HTTP tests, 44 job lifecycle tests and
8 module architecture tests. The 26 focused tests also passed separately.

The accepted changes are based on `4f507ef429377ff4eafa11fd25bfceaee9bfa59e`.
The Git tree for `apps/backend/src` is `7d18d8c68b61872279508e4cdf224a279249445a`.
Compare it with `git rev-parse HEAD:apps/backend/src` at the G02 commit.
The review note and traceability entry were added after the test run.
