# DG-013 independent worker review

## M06 G02 decision

The owner accepted G02 on 20 December 2026 (IST) after the full regression passed.
DG-013 remains in progress. FR-010/T07 still requires a separately deployed
worker and recovery verification. G03 was pending at G02 acceptance.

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

## G03.4.3 local storage security regression

On 21 December 2026 the revised DG-013 working tree at base `540c351`
passed the local storage checks below. This supports FR-010, NFR-05 and
NFR-06. Owner review is pending. T07 still requires the independent worker.

### Reproduce

Use a trusted local Docker Desktop Linux engine, Docker Compose v2 or later,
Git, Python 3.12+ and curl with AWS SigV4. Tested with Python 3.14.2 and curl
8.18.0. Run from the repository root. Use only synthetic data. The live scripts
need Docker administrator access. Serialize provisioning and administrative
changes. Use a private local filesystem supporting same-directory hard links.

```powershell
python -B scripts/test_storage_security.py -v
python -B scripts/verify_storage.py --fresh
```

The first command runs offline tests with synthetic responses and temporary
files. The second provisions a random Compose project twice on an ephemeral
loopback port. It verifies stable keys, writes both objects, recreates the
provider and checks the volume name, credentials, readback and permissions.
It checks for pre-existing resources before creating a dedicated external
test volume with a unique ownership label. Cleanup validates the resolved
Compose project and volume, runs project-scoped down without volume removal,
then rechecks ownership before removing only the test volume. A mismatch,
interruption or failed cleanup may leave resources for manual inspection.
Never use blanket Docker cleanup. The development stack stays running.

For a new local installation or to resume an interrupted setup, run
`python -B scripts/provision_storage.py`. This starts the docgrid-storage
project at 127.0.0.1:8333 without recreating existing services. SeaweedFS creates
the two buckets on startup. For an existing installation, run these commands.

```powershell
python -B scripts/provision_storage.py --check
python -B scripts/verify_storage.py
```

The check verifies network bindings, inventory, signed identity and normalized
policy readback without changing IAM. It does not test object access. The
regression uses unique iam-probes keys, tests denied management requests,
deletes only its two objects through recovery and verifies NoSuchKey. Inspect
failed probes individually. Never purge a bucket to clear a failed test.

### Provisioning and recovery

The bootstrap file and three role files under infrastructure/docker/secrets
are local plaintext. Keep them out of logs, source control and build contexts.
Only the bootstrap file is mounted into SeaweedFS. Give each consumer only
its own file. New credential directories have restricted permissions. Existing
ACLs are preserved. Review inherited access before sharing the host.

Each credential is flushed and synced to a private temporary file, then linked
to its final name without replacing anything. Unsupported hard links fail
closed. A crash can leave a .pending- file containing secrets. Keep it private,
stop competing writers and check the final file and server inventory before
resuming. If the final file is absent and the principal does not exist,
provisioning can retry creation. If the file is corrupt or an established
identity has lost its key, stop and restore the original file from trusted
backup. Never rotate credentials or remove a volume as an automatic repair.

The script rejects duplicate key material before creating restricted users.
It checks each active access-key ID against internal IAM readback and requires
a signed STS GetCallerIdentity response matching the username and ARN. All
principals must pass before policy registration. A missing attachment requires
a fresh proof immediately before the grant. A retry with the same valid files
can complete an interrupted create or grant. Key, ownership or policy drift
requires manual reconciliation. This assumes one trusted local administrator
at a time. Proof and attachment are separate provider operations.

### Results and limits

All 18 offline tests passed. The isolated run passed 50 regression requests
in 50 attempts, plus 15 signed identity checks in 21 attempts across initial
provisioning, repeat provisioning and recreation. Six startup transport
failures occurred before any HTTP response. The existing stack passed 49
regression requests in 49 attempts and four identity checks in four attempts.
HTTP_CHECKS counts unique validated request cases. HTTP_ATTEMPTS includes
unsuccessful transfers. STS counters are separate and printed per provisioning
pass. The readiness loop retries only selected no-response curl failures,
up to ten attempts within a 30-second budget. Unexpected statuses, XML,
partial transfers and payload mismatches fail immediately.

Each run covered 24 signed role cases, eight anonymous cases, nine management
denials, two administrative controls, two cross-role reads, two final integrity
reads and two absence checks. The isolated run included one extra recreation
read. Both writer PUTs occurred before recreation. Each run observed 32 HTTP
403 AccessDenied responses and two HTTP 404 NoSuchKey responses. Management
checks covered CreateBucket, ListUsers and CreateUser per role. Readback found
no probe users or buckets. Global read-only IAM also applies to writes, so
these results cannot isolate its effect from the per-user policy.

The lab worker can read any known original key. Before independent deployment,
limit access to the authorized workspace and assigned object as required by
[the security baseline](05-security.md). Policy normalization covers singleton
Action and Resource arrays and their ordering. Statements remain order-sensitive.
Runtime checks do not attest every running image or flag. Conditional publication,
service authentication, power-loss durability and SDK integration remain separate work.
## O5 and M06 functional verification

The earlier pending-T07 statements describe the historical G02/G03 checkpoints.
O5 now supplies local independent OCR worker and crash-recovery evidence:
[DG-013 OCR verification](dg013-ocr-verification.md).
Formal acceptance and credential remediation remain pending.
