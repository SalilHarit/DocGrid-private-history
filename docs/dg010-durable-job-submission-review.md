# DG-010 durable job submission review

Date: 2026-12-20

Status: Owner accepted; PR #34 merged on 2026-12-20.

## Scope

M04 / DG-010 / FR-006 / FR-007 / T05 / NFR-02.

Durable owner-scoped job submission and idempotency.
No background job execution is introduced.

## Design

PostgreSQL owns authoritative job admission.

The idempotency namespace includes workspace, actor,
operation and caller-supplied key. SHA-256 identifies
canonical version and job-type request fields.

A transaction-scoped advisory lock serializes requests
for the same namespace and key. Database uniqueness
is the final integrity safeguard.

Job and idempotency records commit atomically.
The HTTP response is produced after transaction completion.

Composite foreign keys enforce consistent ownership and
document-version membership. Additional unique indexes
increase metadata write and storage overhead.

Runtime grants allow selection and insertion only on the
new tables.

Alternatives considered:

- Process-local locking: insufficient across JVMs.
- Unique constraint with losing-transaction rollback:
  viable alternative requiring conflict retry handling.
- Transaction-scoped advisory locking: selected for
  explicit admission serialization and bounded waiting.

## Verification

Command from apps/backend:

    .\gradlew.bat clean build --console=plain

Observed working-tree result:

- 104 tests passed.
- 0 failures.
- 0 errors.
- 0 skipped.
- Duration: 92 seconds.

New tests:

- validatesDurableJobMigration
- restrictsDurableJobRuntimePrivileges
- enforcesJobOwnershipAndIdempotencyConstraints
- jobSubmissionIsIdempotentAndOwnerScoped
- concurrentJobSubmissionsCommitExactlyOneJob
- failedIdempotencyInsertRollsBackJob
- acceptedJobSurvivesJvmTermination

The restart experiment uses independently launched JVMs
with the same disposable PostgreSQL database.

## Limitations and deferred work

- Only QUEUED state is implemented.
- Execution, leases, retry, cancellation and terminal
  results require DG-011.
- Sustained contention, queue growth, admission quotas
  and idempotency retention policy are not verified.
- Concurrent identical requests were tested; sustained
  multi-process submission contention remains unverified.
- Actual JDBC acknowledgement loss is unverified.
- The restart test does not establish power-loss durability.
- Runtime grants are checked through database privileges;
  the integration fixture uses container database credentials.
- No exactly-once execution guarantee.
- Development-only authentication and deployment scope.
- Hosted CI deferred under CI-01.

## Migration and rollback

V6 is forward-only. Application rollback must preserve
accepted job and idempotency records. Do not drop the
tables or rewrite an applied migration as a shortcut.

## Review question

Does scoped serialization and atomic database admission
provide a sufficient foundation for DG-011 fenced claims
and execution, without introducing unnecessary coupling?

Owner acceptance recorded through PR #34.

Merge revision:
ed75da8bb1688f1cfdc45177810209a66b5e31cd

The historical 104-test working-tree result is retained.
Subsequent DG-011 committed-head verification includes
durable submission regression coverage.
