# DocGrid | Engineering handoff v0.1
Baseline: 2026-11-30 | Progress snapshot: 2026-12-22 | M08 in progress

DocGrid is a self-hosted PDF processing and search project for learning Java backend engineering and distributed systems. The backend scaffold lives in `apps/backend`. The repository now includes document processing, independent workers, event-driven coordination and an in-progress search and embedding subsystem.

[DG-013 local storage provisioning and security checks](docs/dg013-independent-worker-review.md#g0343-local-storage-security-regression)

## Reading order
1. `docs/01-charter.md` â€” business scope and stakeholders.
2. `docs/02-SRS.md` â€” normative requirements and acceptance criteria.
3. `docs/03-architecture.md` â€” staged HLD and boundaries.
4. `docs/04-detailed-design.md` â€” first vertical slice and durable jobs.
5. `contracts/openapi.yaml` â€” proposed stage-1 interface.
6. `docs/05-security.md` and `docs/06-verification.md` â€” controls and release evidence.
7. `docs/07-development.md`, `AGENTS.md`, `CONTRIBUTING.md` â€” implementation rules.
8. `planning/backlog.csv`, `planning/traceability.csv`, `docs/08-roadmap.md` â€” execution.
9. `docs/adr/0001-baseline.md`, `docs/09-operations.md`, `docs/10-learning.md` â€” decisions, runbooks and learning.

The milestone plan is staged: Kafka and independent services were introduced in M06–M07; Kubernetes and release-hardening remain planned. All changes remain subject to milestone acceptance. All thresholds are proposed lab targets. The SRS controls scope and the API contract follows the SRS. Resolve conflicts through a reviewed change.

## M01 toolchain

Use JDK 21 (verified with Temurin 21.0.10+7), Spring Boot 4.2.1 and the checked-in Gradle 9.9.3 Wrapper. The Wrapper checks the distribution SHA-256 on download. See [ADR-0002](docs/adr/0002-m01-toolchain.md) for the toolchain decision.

Start Docker Desktop with Linux containers. From a clean checkout, run the M01 verification from the repository root in PowerShell.

```powershell
.\scripts\verify-backend.ps1
```

The script verifies the Gradle Wrapper JAR and runs the full build, including Flyway against a fresh PostgreSQL database started by Testcontainers. It uses its own database and needs no Compose stack or development credentials. Record the commit and local result on the pull request. Hosted CI is deferred. [Architecture and review procedure](docs/06-verification.md#m01-local-verification)

See the [M01 owner walkthrough](docs/m01-owner-walkthrough.md) for the verification results and M02 kickoff approval.

The [DG-007 review note](docs/dg007-upload-review.md) describes the M02 upload schema, local size limits, and acceptance checks.

## Run locally with PostgreSQL

From the repository root in PowerShell, create the local database settings from the example.

```powershell
if (-not (Test-Path infrastructure/docker/.env)) {
    Copy-Item infrastructure/docker/.env.example infrastructure/docker/.env
}
```

Fill in the three password settings in `infrastructure/docker/.env` with distinct local values. A fresh `[guid]::NewGuid().ToString('N')` works for each value. If you already have a development volume, keep its original `DOCGRID_DB_PASSWORD` and add the migration and runtime settings. Git ignores this file.

```powershell
$compose = @('compose', '--env-file', 'infrastructure/docker/.env', '-f', 'infrastructure/docker/compose.yml')
docker @compose up -d --wait --wait-timeout 60 postgres
docker @compose run --rm db-init
```

Compose uses PostgreSQL 17.12 pinned by image digest. It publishes the database on `127.0.0.1:55432` by default and saves data in a named volume. If you change `DOCGRID_DB_PORT`, use the same value for Compose and the app.

After `db-init` succeeds, load the migration and runtime credentials and start the `dev` profile. The bootstrap password stays in the Compose settings.

```powershell
$settings = Get-Content -Raw infrastructure/docker/.env | ConvertFrom-StringData
$env:DOCGRID_DB_PORT = $settings.DOCGRID_DB_PORT
$env:DOCGRID_DB_MIGRATION_PASSWORD = $settings.DOCGRID_DB_MIGRATION_PASSWORD
$env:DOCGRID_DB_RUNTIME_PASSWORD = $settings.DOCGRID_DB_RUNTIME_PASSWORD
cd apps/backend
$env:DOCGRID_DEV_PASSWORD = [guid]::NewGuid().ToString('N')
try {
    .\gradlew.bat bootRun --args='--spring.profiles.active=dev'
} finally {
    Remove-Item Env:DOCGRID_DEV_PASSWORD, Env:DOCGRID_DB_MIGRATION_PASSWORD, Env:DOCGRID_DB_RUNTIME_PASSWORD
}
```

On startup, Flyway connects as `docgrid_migrator` to apply migrations, and Hibernate connects as `docgrid_app` to validate the schema. In another terminal, run `curl.exe --fail http://127.0.0.1:8080/actuator/health/readiness` and look for `"status":"UP"`. Readiness includes PostgreSQL and returns HTTP 503 during a database outage. Use `/actuator/health/liveness` to check whether the app process is still healthy.

The dev profile exposes metrics over loopback with Spring Security authentication. Run `curl.exe --fail --user user http://127.0.0.1:8080/actuator/metrics` and enter the dev password when prompted. The endpoint lists JVM, HTTP request and Hikari connection-pool meters. See [local verification](docs/06-verification.md#m01-local-verification) for the automated outage and recovery check.

After stopping the app, return to the repository root and run `docker @compose down` in the same shell. The named volume keeps the database for the next run.

## Upload a synthetic PDF locally

The dev API uses HTTP Basic and a session CSRF token. The default private storage root is `.docgrid/storage` under your user directory. Set `DOCGRID_STORAGE_ROOT` before starting the app to use another private directory. On Windows, use a directory whose access controls restrict other users.

With the dev app running, replace the fixture path with a synthetic PDF you own. Each `--user user` invocation prompts for the dev password. Use your configured username if you changed it.

```powershell
$base = 'http://127.0.0.1:8080'
$cookies = New-TemporaryFile
try {
    $response = curl.exe --fail-with-body --silent --show-error --user user --cookie-jar $cookies.FullName "$base/api/v1/csrf"
    if ($LASTEXITCODE -ne 0) { throw 'Could not obtain an upload token' }
    $token = $response | ConvertFrom-Json
    curl.exe --fail-with-body --user user --cookie $cookies.FullName --header "$($token.headerName): $($token.token)" --form 'file=@synthetic.pdf' "$base/api/v1/documents"
} finally {
    Remove-Item -LiteralPath $cookies.FullName
}
```

A successful request returns HTTP 201 with the document ID, checksum, size, and workspace duplicate flag.

## List and download your PDFs

Use the same dev credentials that uploaded the file. These read requests use HTTP Basic and do not require a CSRF token.

```powershell
$id = 'replace-with-your-upload-id'
curl.exe --fail-with-body --user user "$base/api/v1/documents?page=0&size=20"
curl.exe --fail-with-body --user user "$base/api/v1/documents/$id"
curl.exe --fail --user user --output downloaded.pdf "$base/api/v1/documents/$id/content"
```

To try owner isolation locally, set `DOCGRID_DEV_SECOND_USER` to a distinct username and `DOCGRID_DEV_SECOND_PASSWORD` to a separate password before starting the dev app. Both accounts use the same local workspace. Their lists and downloads are owner-scoped. Attempting to look up or download another owner's ID returns HTTP 404. See the [DG-008 review note](docs/dg008-document-access-review.md) for the scope and tests.

## Optional development upload recovery

The durable upload lifecycle is documented in
[ADR-0003](docs/adr/0003-durable-upload-lifecycle.md)
and the [M02 recovery review](docs/m02-upload-recovery-review.md).

Scheduled recovery is disabled by default.

With the existing development database and credentials
configured, enable it explicitly from apps/backend:

```powershell
.\gradlew.bat bootRun --args='--spring.profiles.active=dev --docgrid.recovery.scheduling.enabled=true'
```

Use synthetic development data only.

The default initial delay and fixed delay are 30 seconds.
The recovery worker discovers at most 25 candidates per batch.

Upload attempts are registered before staging bytes are created.
Recovery targets deterministic files associated with durable records.
Historical anonymous artifacts require offline review.

This configuration permits guarded reclamation of unpublished
upload artifacts. It does not authorize automatic deletion of
published documents or referenced originals.

See the [operations runbook](docs/09-operations.md#m02-development-upload-recovery)
for inspection, incident handling and offline reconciliation.


## Engineering progress and roadmap

**Status as of 22 December 2026:** M01–M07 accepted; M08 implementation underway; M09–M12 planned. These are **milestone acceptance states**, not an estimate of percent engineering effort or production readiness.

```text
Accepted  7/12  ███████░░░░░  58% of milestones
Active    1/12  ▒
Planned   4/12  ░░░░
```

| Milestone | Focus | Status | Evidence / next gate |
| --- | --- | --- | --- |
| M01 | Foundation, toolchain, PostgreSQL | Accepted | [Owner walkthrough](docs/m01-owner-walkthrough.md) |
| M02 | Authenticated document lifecycle | Accepted | [Closure](docs/m02-owner-closure.md) |
| M03 | Bounded PDF extraction | Accepted | [Closure](docs/m03-owner-closure.md) |
| M04 | Durable jobs and idempotency | Accepted | [DG-010](docs/dg010-durable-job-submission-review.md) |
| M05 | Module boundaries and contention | Accepted | [DG-012](docs/dg012-module-verification-review.md) |
| M06 | Independent OCR worker and object storage | Accepted | [DG-013](docs/dg013-independent-worker-review.md) |
| M07 | Kafka, outbox/inbox and service isolation | Accepted | [DG-014](docs/dg014-t08-verification.md) |
| **M08** | **Search, comparison, Redis, embeddings and DAG** | **In progress** | [DG-015 merge #42](https://github.com/SalilHarit/DocGrid-private-history/pull/42); T09 and DG-016 pending |
| M09 | OIDC, security and reconciliation | Planned | T10 |
| M10 | Observability and delivery automation | Planned | T11 partial |
| M11 | Kubernetes deployment and rollout | Planned | T11 complete |
| M12 | Benchmarks, resilience and release evidence | Planned | T12–T14 |

### Visual milestone timeline

The diagram represents **delivery order, not calendar dates or elapsed time**. The original [12-week plan](docs/08-roadmap.md) is indicative and must be re-estimated against actual progress.

```mermaid
flowchart LR
    A["M01–M03<br/>Foundation · Documents · PDF<br/>ACCEPTED"] --> B["M04–M05<br/>Jobs · Architecture<br/>ACCEPTED"]
    B --> C["M06–M07<br/>Workers · Events<br/>ACCEPTED"]
    C --> D["M08<br/>Search · Redis · Embeddings · DAG<br/>IN PROGRESS"]
    D --> E["M09–M10<br/>Security · Observability<br/>PLANNED"]
    E --> F["M11–M12<br/>Kubernetes · Evaluation<br/>PLANNED"]
    classDef done fill:#dcfce7,stroke:#166534,color:#14532d
    classDef active fill:#fef3c7,stroke:#92400e,color:#78350f
    classDef planned fill:#e5e7eb,stroke:#64748b,color:#1f2937
    class A,B,C done
    class D active
    class E,F planned
```

### Latest integration checkpoint: DG-015

[PR #42](https://github.com/SalilHarit/DocGrid-private-history/pull/42) merged into `main` on **22 December 2026** (merge commit `aa5da823`). The integrated slice includes authorized lexical search, document comparison, a Redis candidate cache, pgvector-backed durable embedding work, and a separately packaged local Ollama embedding worker.

**Verified locally:** on source commit `f31edb5`, `clean test embeddingDistribution --no-daemon --rerun-tasks` completed `BUILD SUCCESSFUL` (19 Gradle tasks). An isolated real-model smoke produced a 768-dimensional near-unit-norm vector and an `EMBEDDED` work item. These results do not establish crash-recovery or full M08 acceptance.

**Remaining M08 gates:** final test-count/skip review; worker crash/restart, concurrent claim, expired-lease fencing and model retry tests; semantic retrieval quality and authorization checks; DG-016 DAG implementation and T09 acceptance. See the [roadmap and acceptance notes](docs/08-roadmap.md).

## Native PDF text extraction

The dev API supports POST /api/v1/documents/{id}/extract-text
with authentication, CSRF protection and owner-scoped access.

The response contains native text or an OCR_REQUIRED outcome.
See [DG-009 implementation and verification](docs/dg009-pdf-text-extraction-review.md).

M03 accepted. See docs/m03-owner-closure.md.


## Durable job submission (M04)

The development API accepts durable extraction requests:

- POST /api/v1/jobs
- GET /api/v1/jobs/{id}

Submission requires authentication, CSRF protection, an
Idempotency-Key header and an owned document version ID.

This section records the original M04 submission contract. Independent execution was introduced in later milestones; see the current progress table above.

See [DG-010 review](docs/dg010-durable-job-submission-review.md).

## Module verification (M05)

M04 is owner accepted.

DG-012 introduces automated module dependency checks
and a controlled resource contention benchmark baseline.

Local verification includes 274 backend tests, 5800
verified benchmark jobs, PostgreSQL timestamp regression
tests, JVM profiling and mixed HTTP/background workloads.

See [DG-012 engineering review](docs/dg012-module-verification-review.md).

This section preserves the original DG-012 verification baseline. See the current milestone status above.
