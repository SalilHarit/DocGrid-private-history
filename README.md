# DocGrid | Engineering handoff v0.1
Baseline: 2026-11-30 â€¢ Status: owner approved the design baseline and M01 kickoff

DocGrid is a self-hosted PDF processing and search project for learning Java backend engineering and distributed systems. The backend scaffold lives in `apps/backend`. Document upload and retrieval begin in M02.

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

M01 covers repository setup, toolchain verification, the backend scaffold, and local database and build checks. Kafka, Kubernetes, distributed services, and frontend polish require milestone approval. All thresholds are proposed lab targets. The SRS controls scope and the API contract follows the SRS. Resolve conflicts through a reviewed change.

## M01 toolchain

Use JDK 21 (verified with Temurin 21.0.10+7), Spring Boot 4.2.0 and the checked-in Gradle 9.9.3 Wrapper. The Wrapper checks the distribution SHA-256 on download. See [ADR-0002](docs/adr/0002-m01-toolchain.md) for the toolchain decision.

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


## Engineering milestone status

M01 through M03 accepted. M04 authorized.

See [M02 milestone closure](docs/m02-owner-closure.md)
for verification evidence and remaining limitations.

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

Jobs return QUEUED. Worker execution is not yet enabled.

See [DG-010 review](docs/dg010-durable-job-submission-review.md).

## Module verification (M05)

M04 is owner accepted.

DG-012 introduces automated module dependency checks
and a controlled resource contention benchmark baseline.

Local verification includes 274 backend tests, 5800
verified benchmark jobs, PostgreSQL timestamp regression
tests, JVM profiling and mixed HTTP/background workloads.

See [DG-012 engineering review](docs/dg012-module-verification-review.md).

M05 owner acceptance remains pending.
