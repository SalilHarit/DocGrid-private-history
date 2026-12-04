# M01 owner walkthrough

**DG-006 · NFR-05 · T14 (M01 portion)**

**Decision pending · Owner walkthrough and approval to start M02**

## What to review

1. **Setup.** Can you tell which command runs the checks and which steps start the development app? The verifier runs against a disposable test database. The development app uses the Compose database with a named volume.
2. **Evidence.** Check the [recorded results](#recorded-evidence) for the five passing tests, the `UP` health response, and one successful V1 migration. Confirm that Flyway applies migrations as `docgrid_migrator` and that the runtime role lacks schema creation and migration history read access.
3. **Scope.** M01 is the Spring Boot and database foundation. M02 begins with DG-007, document upload and private storage. See the [milestone plan](08-roadmap.md).

Use the recorded results for the review. The steps below let you reproduce them locally.

## What to send back

- **PR review.** Reply **approve PR #14** if the walkthrough and tracking updates are accurate, or name the change you want.
- **Milestone decision.** Reply **approve M02** if the foundation is ready for DG-007, or **hold M02** with the blocker. Add one sentence in your own words explaining which database each local path uses. Record the decision on the DG-006 issue.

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

## Local health and metrics follow-up

Stopping PostgreSQL in an isolated Compose run exposed a gap in the current setup. Aggregate health returned HTTP 503 while readiness still returned HTTP 200. The local metrics endpoint returned HTTP 404 even with authentication.

The proposed `dev` settings below were tested with command-line overrides on the same backend build. The existing loopback bind and Spring Security settings apply.

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,metrics
  endpoint:
    health:
      group:
        readiness:
          include: readinessState,db
```

| Scenario | Result with the proposed settings |
|---|---|
| PostgreSQL is available | Readiness and liveness returned HTTP 200. |
| PostgreSQL stops | Readiness returned HTTP 503 and liveness returned HTTP 200. |
| Read Actuator metrics | HTTP 401 anonymously and HTTP 200 with dev credentials. The JVM memory metric, HTTP request timer and Hikari pool metrics were available. The pool maximum was five. |
| Read PostgreSQL statistics | The runtime role could read connections, commits, cache hits, block reads, temporary bytes and deadlocks from `pg_stat_database` for `docgrid`. |

For local diagnosis, use the application metrics and PostgreSQL's built-in statistics. Keep the existing resource limits until a representative workload shows a bottleneck. Metrics collection, history and alerting belong to the later observability milestone.
