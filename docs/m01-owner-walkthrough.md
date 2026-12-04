# M01 owner walkthrough

**DG-006 · NFR-05 · T14 (M01 portion)**

**Decision pending · Owner walkthrough and approval to start M02**

M01 delivers a Spring Boot scaffold, a local PostgreSQL setup, and a repeatable migration check. The owner walkthrough reviews how those pieces fit together and records whether to start M02. The implementation scope and gate are defined in the [milestone plan](08-roadmap.md).

## Walk through the two local paths

1. **Verify a commit.** In a clean checkout with JDK 21 and Docker Linux containers running, execute `.\scripts\verify-backend.ps1` from the repository root. Compare the printed commit with the commit under review. The wrapper builds the backend and Testcontainers starts a disposable PostgreSQL instance. The tests check the scaffold and confirm Flyway applies V1 once. See [verification and failure paths](06-verification.md#m01-local-verification).
2. **Start the development app.** Follow the [README setup](../README.md#run-locally-with-postgresql). Compose starts PostgreSQL, `db-init` provisions database roles, and the Spring Boot `dev` profile applies migrations before reporting health at `/actuator/health`. The `docgrid` bootstrap role provisions access, `docgrid_migrator` owns and migrates the schema, and `docgrid_app` serves application queries with scoped grants. The README setup keeps local database data in a named volume.
3. **Find failure evidence.** The verifier stops when a preflight check fails. A failing Gradle test produces a report under `apps/backend/build/reports/tests/` if the build reaches the test task. If the development app fails to start, check PostgreSQL health and the `db-init` result before examining application startup logs.

The approved verification workflow runs locally with Docker and JDK 21. Hosted CI is deferred as described in the [development guide](07-development.md#automation-and-delivery).

## Recorded evidence

Verified 4 December 2026 on Windows with Temurin JDK 21.0.10+7, Gradle 9.9.3, Docker Engine 29.1.3, and PostgreSQL 17.12. Application source and configuration came from commit `abbd0c102595705be58c374c928932ffa59d35f1`.

| Check | Observed result |
|---|---|
| Clean local build with `.\scripts\verify-backend.ps1` | Passed. Four scaffold tests and one PostgreSQL migration test, with zero failures or skips. |
| Compose development smoke with `up -d --wait --wait-timeout 60 postgres` and `run --rm db-init` | PostgreSQL became healthy and the bootstrap completed. The check used a dedicated Compose project, loopback ports, generated credentials and a temporary in-memory database volume. |
| Start the verified backend JAR with the `dev` profile and query `/actuator/health` | Reported `UP`. Database inspection found one successful V1 entry. The runtime role had schema usage and lacked schema creation and Flyway history read privileges. |

This evidence covers a fresh local database. T14 module boundary checks are scheduled for M05. M02 document acceptance tests and the owner decision remain pending.

## Owner review

- Explain which database the verifier uses and which one the development app uses.
- Identify the role that applies a migration and where you would start looking if the app failed to report health.
- Record **approve M02** or **hold M02** on the DG-006 issue, with any blocker or follow-up. Approval records M01 completion and opens the M02 gate for DG-007.
