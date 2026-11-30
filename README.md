# DocGrid | Engineering handoff v0.1
Baseline: 2026-11-30 • Status: owner approved the design baseline and M01 kickoff

DocGrid is a self-hosted PDF processing and search project for learning Java backend engineering and distributed systems. The backend scaffold lives in `apps/backend`. Document upload and retrieval begin in M02.

## Reading order
1. `docs/01-charter.md` — business scope and stakeholders.
2. `docs/02-SRS.md` — normative requirements and acceptance criteria.
3. `docs/03-architecture.md` — staged HLD and boundaries.
4. `docs/04-detailed-design.md` — first vertical slice and durable jobs.
5. `contracts/openapi.yaml` — proposed stage-1 interface.
6. `docs/05-security.md` and `docs/06-verification.md` — controls and release evidence.
7. `docs/07-development.md`, `AGENTS.md`, `CONTRIBUTING.md` — implementation rules.
8. `planning/backlog.csv`, `planning/traceability.csv`, `docs/08-roadmap.md` — execution.
9. `docs/adr/0001-baseline.md`, `docs/09-operations.md`, `docs/10-learning.md` — decisions, runbooks and learning.

M01 covers repository setup, toolchain verification, the backend scaffold, and database and CI checks. Kafka, Kubernetes, distributed services, and frontend polish require milestone approval. All thresholds are proposed lab targets. The SRS controls scope and the API contract follows the SRS. Resolve conflicts through a reviewed change.

## M01 toolchain

Use JDK 21 (verified with Temurin 21.0.10+7), Spring Boot 4.2.0 and the checked-in Gradle 9.9.3 Wrapper. The Wrapper checks the distribution SHA-256 on download. See [ADR-0002](docs/adr/0002-m01-toolchain.md) for the toolchain decision.

From the repository root in PowerShell, build and test the scaffold.

```powershell
cd apps/backend
.\gradlew.bat --no-daemon clean build
```

Start the `dev` profile from `apps/backend` to check the service on your machine.

```powershell
$env:DOCGRID_DEV_PASSWORD = [guid]::NewGuid().ToString('N')
try {
    .\gradlew.bat bootRun --args='--spring.profiles.active=dev'
} finally {
    Remove-Item Env:DOCGRID_DEV_PASSWORD
}
```

In another terminal, run `curl.exe --fail http://127.0.0.1:8080/actuator/health`. Look for `"status":"UP"` in the JSON response. The dev profile and test suite run without PostgreSQL at this step. The tests start a loopback server on a random port and check health, anonymous access and database isolation.

## Copyright
Copyright © 2026 SalilHarit. All rights reserved.
